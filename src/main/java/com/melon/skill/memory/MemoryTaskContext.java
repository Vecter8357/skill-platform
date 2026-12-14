package com.melon.skill.memory;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.melon.skill.support.Checks.require;
import static com.melon.skill.support.Checks.traceIdentifier;
/**
 * 任务上下文模型及其输入校验逻辑，校验字段结构和摘要长度。
 */

public record MemoryTaskContext(int schemaVersion, String reportId, String intent, Task task, List<Constraint> constraints) {
    record Task(String summary, String inputRef) {}
    record Constraint(String id, Level level, Code code) {}
    enum Level { REQUIRED, PREFERENCE }
    public enum Code { USE_PASTED_TEXT_ONLY, PRESERVE_LINE_BREAKS, COLLAPSE_LINE_BREAKS, RETURN_RESULT_ONLY,
        ATTACHMENT_ONLY, KNOWLEDGE_BASE_REQUIRED }

    public static MemoryTaskContext read(JsonNode data) {
        fields(data, Set.of("schemaVersion", "reportId", "intent", "task", "constraints"));
        require(data.path("schemaVersion").isIntegralNumber() && data.path("schemaVersion").canConvertToInt()
                && data.path("schemaVersion").intValue() == 1, "不支持的任务上下文版本");
        String report = data.path("reportId").textValue();
        String intent = data.path("intent").textValue();
        traceIdentifier(report);
        traceIdentifier(intent);
        JsonNode task = data.path("task");
        fields(task, Set.of("summary", "inputRef"));
        String ref = task.path("inputRef").textValue();
        if (task.has("inputRef")) traceIdentifier(ref);
        String summary = requireReportText(task.path("summary").textValue(), 240);
        return new MemoryTaskContext(1, report, intent, new Task(summary, ref), data.has("constraints") ? readConstraints(data.path("constraints")) : List.of());
    }

    static String requireReportText(String text, int limit) {
        require(text != null && !text.isBlank() && text.codePointCount(0, text.length()) <= limit, "需要简短的非空文本");
        return text;
    }

    static List<Constraint> readConstraints(JsonNode constraints) {
        require(constraints.isArray() && constraints.size() <= 12, "无效的任务约束列表");
        var ids = new HashSet<String>();
        var codes = new HashSet<Code>();
        var items = new ArrayList<Constraint>();
        for (JsonNode item : constraints) {
            fields(item, Set.of("id", "level", "code"));
            String id = item.path("id").textValue();
            traceIdentifier(id);
            Code code = Code.valueOf(item.path("code").asText(""));
            Level level = Level.valueOf(item.path("level").asText(""));
            require(ids.add(id) && codes.add(code), "任务约束标识或编码重复");
            items.add(new Constraint(id, level, code));
        }
        return List.copyOf(items);
    }

    static void fields(JsonNode data, Set<String> allowed) {
        require(data != null && data.isObject(), "需要结构化 JSON 对象");
        data.fieldNames().forEachRemaining(name -> require(allowed.contains(name), "任务字段不在允许清单内"));
    }

}
