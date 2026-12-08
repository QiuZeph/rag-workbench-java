package com.ragworkbench.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.ragworkbench.error.RagException;
import com.ragworkbench.shared.AccessPolicy;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

final class ApiInput {
    private final JsonNode data;

    ApiInput(JsonNode data) {
        this.data = data == null ? JsonNodeFactory.instance.objectNode() : data;
        if (!this.data.isObject()) throw invalid();
    }

    static RagException invalid() {
        return new RagException("INVALID_REQUEST", "请求参数格式不正确。");
    }

    String text(String name) { return optional(name, node -> text(node, 4000, true)); }
    String requiredText(String name) { return require(text(name)); }
    String content(String name) { return optional(name, node -> text(node, 100_000, false)); }
    String id(String name) { return optional(name, node -> id(node)); }
    String requiredId(String name) { return require(id(name)); }

    List<String> ids(String name, int minimum) { return list(name, minimum, 1000, ApiInput::id); }
    List<String> headings() { return list("headingPath", 0, 20, node -> text(node, 4000, true)); }
    List<String> texts(String name, int max) { return list(name, 0, max, node -> text(node, 4000, true)); }

    Boolean bool(String name) {
        return optional(name, node -> {
            if (!node.isBoolean()) throw invalid();
            return node.booleanValue();
        });
    }

    Integer integer(String name, int min, int max) {
        return optional(name, node -> {
            if (!node.isNumber() || !node.canConvertToExactIntegral() || !node.canConvertToInt()
                    || node.intValue() < min || node.intValue() > max) throw invalid();
            return node.intValue();
        });
    }

    Double number(String name, double min, double max) {
        return optional(name, node -> {
            if (!node.isNumber() || !Double.isFinite(node.doubleValue())
                    || node.doubleValue() < min || node.doubleValue() > max) throw invalid();
            return node.doubleValue();
        });
    }

    String role() { return optional("accessRole", ApiInput::role); }
    String department() { return optional("department", node -> department(text(node, 64, true))); }
    List<String> roles() { return list("accessRoles", 0, 32, ApiInput::role); }

    <T> T enumeration(String name, Function<String, T> parse) {
        return optional(name, node -> enumValue(text(node, 64, false), parse));
    }

    <T> List<T> list(String name, int min, int max, Function<JsonNode, T> element) {
        return optional(name, node -> {
            if (!node.isArray() || node.size() < min || node.size() > max) throw invalid();
            var result = new ArrayList<T>(node.size());
            node.forEach(value -> result.add(element.apply(value)));
            return List.copyOf(result);
        });
    }

    private <T> T optional(String name, Function<JsonNode, T> validate) {
        var node = data.get(name);
        return node == null ? null : validate.apply(node);
    }

    static String text(JsonNode node, int max, boolean strip) {
        if (!node.isTextual()) throw invalid();
        String raw = node.textValue();
        String trimmed = raw.strip();
        String value = strip ? trimmed : raw;
        if (trimmed.isEmpty() || value.length() > max) throw invalid();
        return value;
    }

    private static String id(JsonNode node) {
        if (!node.isTextual() || node.textValue().isEmpty() || node.textValue().length() > 128) throw invalid();
        return node.textValue();
    }

    static String department(String value) {
        if (value == null) return null;
        String stripped = value.strip();
        if (stripped.isEmpty() || stripped.getBytes(StandardCharsets.UTF_8).length > 64) throw invalid();
        return stripped;
    }

    private static String role(JsonNode node) {
        String value = text(node, 64, true);
        if (!AccessPolicy.ROLE_NAME.matcher(value).matches()) throw invalid();
        return value;
    }

    static <T> T optionalEnum(String value, Function<String, T> parse) {
        return value == null || value.isEmpty() ? null : enumValue(value, parse);
    }

    static <T> T enumValue(String value, Function<String, T> parse) {
        try {
            return parse.apply(value);
        } catch (IllegalArgumentException ignored) {
            throw invalid();
        }
    }

    static <T> T require(T value) {
        if (value == null) throw invalid();
        return value;
    }
}
