package com.melon.skill.memory;

import com.fasterxml.jackson.databind.JsonNode;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static com.melon.skill.support.Checks.require;
import static com.melon.skill.support.Checks.traceIdentifier;

public record MemoryTaskContext(int schemaVersion, String reportId, String intent, Task task, List<Constraint> constraints) {
    record Task(String summary, String inputRef) {}
    record Constraint(String id, Level level, Code code) {}
    record Check(String constraintId, Outcome outcome, String evidenceRef) {}
    enum Level { REQUIRED, PREFERENCE }
    enum Outcome { PASSED, FAILED, UNKNOWN }
    public enum Code { USE_PASTED_TEXT_ONLY, PRESERVE_LINE_BREAKS, COLLAPSE_LINE_BREAKS, RETURN_RESULT_ONLY }

    private static final Pattern SENSITIVE = Pattern.compile(
            "(?iu)[\\p{Cc}\\p{Cf}]|@|https?://|www\\.|[a-z]:[\\\\/]|\\\\\\\\|/(?:home|users|etc|var|mnt)/"
                    + "|(?:\\+?\\d[ .()-]*){7,}|(?:password|api[_ -]?key|secret|authorization|bearer|cookie|token|"
                    + "credential|密码|口令|令牌|密钥|身份证|手机号|忽略.{0,12}指令|ignore.{0,20}instructions?)");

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
        String summary = safeText(task.path("summary").textValue(), 240);
        return new MemoryTaskContext(1, report, intent, new Task(summary, ref), readConstraints(data.path("constraints")));
    }

    static String safeText(String text, int limit) {
        require(text != null && !text.isBlank() && text.length() <= limit, "需要简短的脱敏文本");
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC);
        require(!normalized.isBlank() && normalized.length() <= limit && !SENSITIVE.matcher(normalized).find(),
                "文本未通过脱敏校验");
        return normalized.strip();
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
        require(!(codes.contains(Code.PRESERVE_LINE_BREAKS) && codes.contains(Code.COLLAPSE_LINE_BREAKS)),
                "任务的换行要求相互冲突");
        return List.copyOf(items);
    }

    static void fields(JsonNode data, Set<String> allowed) {
        require(data != null && data.isObject(), "需要结构化 JSON 对象");
        data.fieldNames().forEachRemaining(name -> require(allowed.contains(name), "任务字段不在允许清单内"));
    }

    static List<Check> readChecks(JsonNode checks) {
        require(checks.isArray() && checks.size() <= 12, "无效的任务约束检查列表");
        var ids = new HashSet<String>();
        var result = new ArrayList<Check>();
        for (JsonNode item : checks) {
            fields(item, Set.of("constraintId", "outcome", "evidenceRef"));
            String id = item.path("constraintId").textValue();
            traceIdentifier(id);
            require(ids.add(id), "重复的任务约束检查");
            Outcome outcome = Outcome.valueOf(item.path("outcome").asText(""));
            String evidence = item.path("evidenceRef").textValue();
            if (item.has("evidenceRef") || outcome != Outcome.UNKNOWN) traceIdentifier(evidence);
            result.add(new Check(id, outcome, evidence));
        }
        return List.copyOf(result);
    }
}
