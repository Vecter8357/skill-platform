package com.melon.skill.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static com.melon.skill.support.Checks.require;
import static com.melon.skill.workflow.SkillModels.*;
/**
 * Skill 工作流图编译器，校验节点、依赖、绑定和输出映射后生成可执行图。
 */

public final class SkillGraph {
    private static final Pattern FIELD = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,63}");
    private static final Pattern SLUG = Pattern.compile("[a-z][a-z0-9]*(?:-[a-z0-9]+)*");
    private static final Pattern CAPABILITY = Pattern.compile("[a-z][a-z0-9_-]*(?:\\.[a-z][a-z0-9_-]*)+");
    private static final Pattern PRIVATE_FIELD = Pattern.compile(
            "authorization|authheader|header|bearer|token|apikey|password|secret|credential|cookie|path|systemprompt|instructions");
    private static final Set<String> TYPES = Set.of("string", "integer", "number", "boolean", "object", "array", "null");

    /** 验证节点依赖和字段来源，并生成用于执行与证据核对的稳定顺序。 */
    public static List<Node> compile(Definition definition) {
        slug(definition.id());
        slug(definition.intent());
        require(definition.version() > 0, "版本必须大于零");
        schema(definition.inputSchema());
        schema(definition.outputSchema());
        Workflow graph = definition.workflow();
        require(graph != null && graph.nodes() != null && !graph.nodes().isEmpty() && graph.nodes().size() <= 32,
                "DAG 需要 1 至 32 个节点");
        Map<String, Node> indexed = new LinkedHashMap<>();
        for (Node node : graph.nodes()) {
            require(node != null && node.kind() != null && node.effect() != null && node.version() > 0, "节点契约不完整");
            field(node.id());
            if (node.kind() == Kind.SKILL) slug(node.target());
            else capability(node.target());
            require(indexed.putIfAbsent(node.id(), node) == null, "节点 ID 重复");
            require(node.after() != null && node.bindings() != null, "节点依赖和参数映射必须明确声明");
            require(new HashSet<>(node.after()).size() == node.after().size(), "节点依赖重复");
        }
        List<Node> sorted = new ArrayList<>();
        Map<String, Set<String>> ancestors = new HashMap<>();
        while (sorted.size() < indexed.size()) {
            int previous = sorted.size();
            for (Node node : indexed.values()) {
                if (ancestors.containsKey(node.id())) continue;
                require(node.after().stream().allMatch(indexed::containsKey), "引用了不存在的节点");
                if (!ancestors.keySet().containsAll(node.after())) continue;
                Set<String> parents = new HashSet<>(node.after());
                node.after().forEach(parent -> parents.addAll(ancestors.get(parent)));
                checkBindings(node.bindings(), definition.inputSchema(), parents);
                if (node.when() != null) checkBinding(node.when(), definition.inputSchema(), parents);
                ancestors.put(node.id(), parents);
                sorted.add(node);
            }
            require(sorted.size() > previous, "DAG 存在循环依赖");
        }
        require(graph.output() != null && graph.output().keySet().equals(definition.outputSchema().path("properties").properties()
                .stream().map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet())), "DAG 输出映射与输出 Schema 不一致");
        checkBindings(graph.output(), definition.inputSchema(), indexed.keySet());
        return sorted;
    }

    static void checkBindings(Map<String, String> bindings, JsonNode inputSchema, Set<String> visible) {
        require(bindings.size() <= 32, "映射字段过多");
        bindings.forEach((field, path) -> {
            field(field);
            checkBinding(path, inputSchema, visible);
        });
    }

    private static void checkBinding(String path, JsonNode inputSchema, Set<String> visible) {
        require(path != null && path.length() < 200, "映射必须引用输入或上游输出");
        String[] parts = path.split("\\.", -1);
        if (parts.length == 2 && "input".equals(parts[0])) {
            field(parts[1]);
            require(inputSchema.path("properties").has(parts[1]), "映射引用了未知的输入字段");
        } else {
            require(parts.length == 3 && "nodes".equals(parts[0]) && visible.contains(parts[1]), "映射只能引用上游节点");
            field(parts[2]);
        }
    }

    static ObjectNode resolve(Map<String, String> bindings, JsonNode input, Map<String, JsonNode> results) {
        ObjectNode value = JsonNodeFactory.instance.objectNode();
        bindings.forEach((key, path) -> {
            JsonNode field = resolve(path, input, results);
            require(!field.isMissingNode(), "映射缺少值 " + path);
            value.set(key, field);
        });
        return value;
    }

    static JsonNode resolve(String path, JsonNode input, Map<String, JsonNode> results) {
        String[] parts = path.split("\\.");
        if ("input".equals(parts[0])) return input.path(parts[1]);
        return results.getOrDefault(parts[1], JsonNodeFactory.instance.missingNode()).path(parts[2]);
    }

    static void schema(JsonNode schema) {
        require(schema != null && schema.isObject() && "object".equals(schema.path("type").asText())
                && schema.path("properties").isObject() && schema.path("required").isArray(), "需要对象 JSON Schema");
        require(schema.properties().stream().allMatch(entry -> Set.of("type", "properties", "required", "additionalProperties")
                .contains(entry.getKey())), "Schema 包含不受支持的属性");
        require(!schema.has("additionalProperties") || schema.path("additionalProperties").isBoolean(),
                "additionalProperties 必须为布尔值");
        JsonNode properties = schema.path("properties");
        require(properties.size() <= 32, "Schema 字段过多");
        properties.properties().forEach(entry -> {
            field(entry.getKey());
            JsonNode value = entry.getValue();
            require(value.isObject() && value.size() == 1 && TYPES.contains(value.path("type").asText()), "仅支持基础字段类型");
        });
        Set<String> required = new HashSet<>();
        schema.path("required").forEach(key -> require(key.isTextual() && properties.has(key.asText())
                && required.add(key.asText()), "Schema 必填字段无效"));
    }

    static void validate(JsonNode value, JsonNode schema) {
        require(value != null && value.isObject(), "需要 JSON 对象");
        schema.path("required").forEach(field -> require(value.has(field.asText()), "缺少必填字段 " + field.asText()));
        value.properties().forEach(field -> {
            JsonNode shape = schema.path("properties").path(field.getKey());
            require(!shape.isMissingNode(), "未知字段 " + field.getKey());
            boolean valid = switch (shape.path("type").asText()) {
                case "string" -> field.getValue().isTextual();
                case "integer" -> field.getValue().isIntegralNumber();
                case "number" -> field.getValue().isNumber();
                case "boolean" -> field.getValue().isBoolean();
                case "object" -> field.getValue().isObject();
                case "array" -> field.getValue().isArray();
                case "null" -> field.getValue().isNull();
                default -> false;
            };
            require(valid, "字段类型不匹配 " + field.getKey());
        });
    }

    static ObjectNode objectSchema(Map<String, String> names) {
        ObjectNode schema = JsonNodeFactory.instance.objectNode();
        schema.put("type", "object");
        schema.put("additionalProperties", false);
        ObjectNode properties = schema.putObject("properties");
        var required = schema.putArray("required");
        new TreeMap<>(names).forEach((name, type) -> {
            properties.putObject(name).put("type", type);
            required.add(name);
        });
        return schema;
    }

    /** 对象属性按名称排序，数组保留业务顺序，使摘要与属性提交顺序无关。 */
    public static JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            TreeMap<String, JsonNode> fields = new TreeMap<>();
            value.properties().forEach(entry -> fields.put(entry.getKey(), canonical(entry.getValue())));
            ObjectNode ordered = JsonNodeFactory.instance.objectNode();
            fields.forEach(ordered::set);
            return ordered;
        }
        if (value.isArray()) {
            var ordered = JsonNodeFactory.instance.arrayNode();
            value.forEach(item -> ordered.add(canonical(item)));
            return ordered;
        }
        return value;
    }

    static void field(String name) {
        require(name != null && FIELD.matcher(name).matches()
                && !PRIVATE_FIELD.matcher(name.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "")).find(),
                "字段或节点名称无效");
    }

    static void slug(String name) {
        require(name != null && name.length() <= 64 && SLUG.matcher(name).matches(), "需要有效的名称或意图标识");
    }

    static void capability(String id) {
        require(id != null && id.length() <= 100 && CAPABILITY.matcher(id).matches(), "能力 ID 无效");
    }

}
