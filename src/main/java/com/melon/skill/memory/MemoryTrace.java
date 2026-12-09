package com.melon.skill.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.melon.skill.access.MemoryAccess;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static com.melon.skill.support.Checks.require;
import static com.melon.skill.support.Checks.traceIdentifier;
/**
 * Memory 事件轨迹模型，定义事件类型、字段校验和敏感字段过滤规则。
 */

public record MemoryTrace(String eventId, String traceId, String rootRequestId, String producerId, int sequence,
                           Type type, String intent, JsonNode data) {
    public enum Type { TASK_STARTED, MODEL_REQUEST, MODEL_RESPONSE, TOOL_RESULT, SKILL_STARTED, SKILL_RESULT,
        SKILL_OBSERVATION, TASK_COMPLETED }

    private static final Pattern SENSITIVE = Pattern.compile("(?i)authorization|password|token|apikey|secret|credential|cookie|prompt");
    private static final Set<String> FIELD_TYPES = Set.of("STRING", "NUMBER", "BOOLEAN", "OBJECT", "ARRAY", "NULL");

    void validate(MemoryAccess.Role role) {
        for (String value : new String[]{eventId, traceId, rootRequestId, producerId, intent}) traceIdentifier(value);
        require(sequence >= 1 && sequence <= 512 && type != null && data != null && data.isObject(), "无效的轨迹事件");
        require(data.toString().length() <= 8192, "轨迹事件超出大小限制");
        if (role == MemoryAccess.Role.SCRIPT) {
            require(type == Type.SKILL_STARTED || type == Type.SKILL_RESULT || type == Type.SKILL_OBSERVATION,
                    "脚本仅可上报 Skill 调用");
        }
        Set<String> fields = switch (type) {
            case TASK_STARTED -> Set.of("inputFields", "memoryVersions", "inputDigest", "replayMode",
                    "candidateId", "model", "toolsetDigest", "taskContextId");
            case MODEL_REQUEST -> Set.of("round", "inputRef", "tools", "memoryDigest");
            case MODEL_RESPONSE -> Set.of("round", "outputRef", "successful", "toolCalls", "toolNames");
            case TOOL_RESULT -> Set.of("round", "toolCallId", "modelToolName", "capabilityId", "capabilityVersion", "invocationId",
                    "inputFields", "outputFields", "inputRef", "outputRef", "successful", "bindings");
            case SKILL_STARTED -> Set.of("invocationId", "skillId", "version", "requestId", "inputFields");
            case SKILL_RESULT, SKILL_OBSERVATION -> Set.of("invocationId", "skillRunId", "status", "outputFields", "durationMillis");
            case TASK_COMPLETED -> Set.of("status", "validator", "validated", "outputRef", "expectedInvocations", "durationMillis",
                    "constraintChecks");
        };
        Iterator<Map.Entry<String, JsonNode>> entries = data.fields();
        while (entries.hasNext()) {
            var field = entries.next();
            require(fields.contains(field.getKey()), "轨迹字段不在允许清单内");
            switch (field.getKey()) {
                case "inputFields", "outputFields", "bindings" -> mapping(field.getValue(), !field.getKey().equals("bindings"));
                case "toolNames" -> {
                    require(field.getValue().isObject() && field.getValue().size() <= 64, "无效的工具决策映射");
                    field.getValue().fields().forEachRemaining(tool -> {
                        traceIdentifier(tool.getKey());
                        traceIdentifier(tool.getValue().textValue());
                    });
                }
                case "inputDigest", "toolsetDigest", "memoryDigest" -> require(field.getValue().isTextual()
                        && field.getValue().asText().matches("[a-f0-9]{64}"), "无效的轨迹摘要");
                case "model" -> require(field.getValue().isTextual()
                        && field.getValue().asText().matches("[a-zA-Z0-9][a-zA-Z0-9._:/-]{0,119}"), "无效的模型标识");
                case "replayMode" -> require("BASELINE".equals(field.getValue().asText())
                        || "WITH_MEMORY".equals(field.getValue().asText()), "无效的回放类型");
                case "tools", "toolCalls", "expectedInvocations", "memoryVersions" -> {
                    require(field.getValue().isArray() && field.getValue().size() <= 64, "无效的轨迹列表");
                    field.getValue().forEach(item -> traceIdentifier(item.textValue()));
                }
                case "round", "version", "capabilityVersion", "durationMillis" ->
                        require(field.getValue().isIntegralNumber() && field.getValue().canConvertToInt()
                                && field.getValue().asInt() >= (field.getKey().equals("durationMillis") ? 0 : 1), "无效的轨迹数值");
                case "successful", "validated" -> require(field.getValue().isBoolean(), "无效的轨迹状态");
                case "constraintChecks" -> MemoryTaskContext.readChecks(field.getValue());
                default -> traceIdentifier(field.getValue().textValue());
            }
        }
        switch (type) {
            case MODEL_REQUEST -> required("round", "inputRef");
            case TASK_STARTED -> {
                if (data.has("replayMode")) required("inputDigest", "candidateId", "model", "toolsetDigest");
            }
            case MODEL_RESPONSE -> required("round", "outputRef", "successful", "toolCalls", "toolNames");
            case TOOL_RESULT -> required("round", "toolCallId", "modelToolName", "capabilityId", "successful");
            case SKILL_STARTED -> required("invocationId", "skillId", "version", "requestId");
            case SKILL_RESULT, SKILL_OBSERVATION -> required("invocationId", "status");
            case TASK_COMPLETED -> required("status", "validated", "expectedInvocations");
            default -> { }
        }
    }

    private void required(String... fields) {
        for (String field : fields) require(data.hasNonNull(field), "缺少轨迹字段 " + field);
    }

    private static void mapping(JsonNode map, boolean types) {
        require(map.isObject() && map.size() <= 32, "无效的字段来源");
        map.fields().forEachRemaining(field -> {
            traceIdentifier(field.getKey());
            require(!SENSITIVE.matcher(field.getKey().replaceAll("[^A-Za-z]", "")).find(), "不允许上报敏感字段");
            String value = field.getValue().textValue();
            require(value != null && (types ? FIELD_TYPES.contains(value)
                    : value.matches("(input|nodes\\.[a-zA-Z0-9_-]+)\\.[a-zA-Z0-9_-]+")), "无效的字段来源值");
        });
    }

}
