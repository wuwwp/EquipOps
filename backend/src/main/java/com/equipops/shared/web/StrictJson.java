package com.equipops.shared.web;

import java.lang.reflect.Constructor;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import com.equipops.shared.canonical.CanonicalJson;
import com.equipops.shared.canonical.CanonicalizationException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Single strict JSON request parser shared by every API write entry:
 * validates strict RFC 8259 JSON (no duplicate keys at any level, no lone
 * UTF-16 surrogates, no exponent/precision violations), then binds DTO
 * records without scalar coercion, rejects unknown fields and distinguishes
 * missing fields, explicit null and type errors per OpenAPI.
 */
public final class StrictJson {

    private static final JsonMapper TREE_MAPPER = JsonMapper.builder().build();
    private static final Pattern DECIMAL_PATTERN = Pattern.compile("^-?\\d+(\\.\\d+)?$");
    private static final int MAX_INTEGER_DIGITS = 12;
    private static final int MAX_FRACTION_DIGITS = 2;

    private StrictJson() {
    }

    public static <T> T bind(String rawBody, Class<T> type) {
        if (type == null || !type.isRecord()) {
            throw new IllegalArgumentException("StrictJson.bind requires a record type");
        }
        JsonNode root = parseTree(rawBody);
        if (!root.isObject()) {
            throw ApiException.badRequest("字段类型错误: 请求体必须为 JSON 对象");
        }
        return type.cast(bindRecord(root, type, ""));
    }

    public static JsonNode parseTree(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            throw ApiException.badRequest("请求体不能为空");
        }
        try {
            // CanonicalJson enforces strict syntax, duplicate-key rejection at
            // every level, lone-surrogate rejection and number rules.
            CanonicalJson.canonicalize(rawBody);
        } catch (CanonicalizationException exception) {
            throw ApiException.badRequest("请求参数不合法");
        }
        try {
            JsonNode root = TREE_MAPPER.readTree(rawBody);
            if (root == null || root.isMissingNode()) {
                throw ApiException.badRequest("请求参数不合法");
            }
            return root;
        } catch (JacksonException exception) {
            throw ApiException.badRequest("请求参数不合法");
        }
    }

    private static Object bindRecord(JsonNode node, Class<?> recordType, String path) {
        if (!node.isObject()) {
            throw ApiException.badRequest("字段类型错误: " + displayPath(path));
        }
        RecordComponent[] components = recordType.getRecordComponents();
        Set<String> knownNames = new HashSet<>();
        for (RecordComponent component : components) {
            knownNames.add(component.getName());
        }
        for (String fieldName : node.propertyNames()) {
            if (!knownNames.contains(fieldName)) {
                throw ApiException.badRequest("未知字段: " + joinPath(path, fieldName));
            }
        }
        Object[] arguments = new Object[components.length];
        for (int index = 0; index < components.length; index++) {
            RecordComponent component = components[index];
            String fieldName = component.getName();
            String fieldPath = joinPath(path, fieldName);
            StrictField metadata = component.getAnnotation(StrictField.class);
            boolean required = metadata != null && metadata.required();
            boolean nullable = metadata != null && metadata.nullable();
            if (!node.has(fieldName)) {
                if (required) {
                    throw ApiException.badRequest("字段缺失: " + fieldPath);
                }
                arguments[index] = null;
                continue;
            }
            JsonNode value = node.get(fieldName);
            if (value == null || value.isNull()) {
                if (required || !nullable) {
                    throw ApiException.badRequest("字段不能为 null: " + fieldPath);
                }
                arguments[index] = null;
                continue;
            }
            arguments[index] = bindValue(value, component.getGenericType(), fieldPath);
        }
        try {
            Constructor<?> constructor = recordType.getDeclaredConstructors()[0];
            constructor.setAccessible(true);
            return constructor.newInstance(arguments);
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException("Unable to construct strict JSON record " + recordType.getName(),
                    exception);
        }
    }

    private static Object bindValue(JsonNode node, Type type, String path) {
        if (type instanceof ParameterizedType parameterized
                && parameterized.getRawType() == List.class) {
            Type elementType = parameterized.getActualTypeArguments()[0];
            if (!node.isArray()) {
                throw ApiException.badRequest("字段类型错误: " + path);
            }
            List<Object> items = new ArrayList<>(node.size());
            for (int index = 0; index < node.size(); index++) {
                JsonNode item = node.get(index);
                if (item == null || item.isNull()) {
                    throw ApiException.badRequest("字段类型错误: " + path + "[" + index + "]");
                }
                items.add(bindValue(item, elementType, path + "[" + index + "]"));
            }
            return items;
        }
        if (!(type instanceof Class<?> rawType)) {
            throw new IllegalStateException("Unsupported strict JSON field type: " + type);
        }
        if (rawType == String.class) {
            if (!node.isString()) {
                throw ApiException.badRequest("字段类型错误: " + path);
            }
            return node.stringValue();
        }
        if (rawType == Boolean.class || rawType == boolean.class) {
            if (!node.isBoolean()) {
                throw ApiException.badRequest("字段类型错误: " + path);
            }
            return node.booleanValue();
        }
        if (rawType == Integer.class || rawType == int.class) {
            if (!node.isIntegralNumber() || !node.canConvertToInt()) {
                throw ApiException.badRequest("字段类型错误: " + path);
            }
            return node.intValue();
        }
        if (rawType == Long.class || rawType == long.class) {
            if (!node.isIntegralNumber() || !node.canConvertToLong()) {
                throw ApiException.badRequest("字段类型错误: " + path);
            }
            return node.longValue();
        }
        if (rawType == BigDecimal.class) {
            return bindDecimal(node, path);
        }
        if (rawType.isRecord()) {
            return bindRecord(node, rawType, path);
        }
        throw new IllegalStateException("Unsupported strict JSON field type: " + rawType.getName());
    }

    private static BigDecimal bindDecimal(JsonNode node, String path) {
        if (!node.isString()) {
            throw ApiException.badRequest("字段类型错误: " + path + " 必须为十进制字符串");
        }
        String text = node.stringValue();
        if (!DECIMAL_PATTERN.matcher(text).matches()) {
            throw ApiException.badRequest("字段格式错误: " + path + " 必须为十进制字符串");
        }
        BigDecimal value;
        try {
            value = new BigDecimal(text);
        } catch (NumberFormatException exception) {
            throw ApiException.badRequest("字段格式错误: " + path + " 必须为十进制字符串");
        }
        BigDecimal stripped = value.stripTrailingZeros();
        int fractionDigits = Math.max(stripped.scale(), 0);
        int integerDigits = stripped.precision() - stripped.scale();
        if (fractionDigits > MAX_FRACTION_DIGITS || integerDigits > MAX_INTEGER_DIGITS) {
            throw ApiException.badRequest("字段精度超限: " + path);
        }
        return value;
    }

    private static String joinPath(String parent, String child) {
        return parent == null || parent.isEmpty() ? child : parent + "." + child;
    }

    private static String displayPath(String path) {
        return path == null || path.isEmpty() ? "请求体" : path;
    }
}
