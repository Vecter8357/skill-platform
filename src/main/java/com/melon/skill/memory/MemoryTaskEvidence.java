package com.melon.skill.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.melon.skill.workflow.SkillModels;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.melon.skill.memory.MemoryTaskContext.*;
import static com.melon.skill.support.Checks.require;

/** Evidence from one completed host trace. Local references stay out of the model and public view. */
/**
 * 任务证据汇总器，从轨迹证明中提取约束检查结果，供经验发布审核使用。
 */
record MemoryTaskEvidence(String taskContextId, String summary, List<Constraint> constraints, List<Check> checks) {
    private static final Pattern LINE_BREAK = Pattern.compile("\\R");
    static final MemoryTaskEvidence NONE = new MemoryTaskEvidence(null, "", List.of(), List.of());

    static MemoryTaskEvidence read(MemoryTraceProof proof, MemoryTaskInbox tasks) {
        String id = proof.start().path("taskContextId").textValue();
        JsonNode data = proof.end().path("constraintChecks");
        List<Check> checks = data.isMissingNode() ? List.of() : readChecks(data);
        if (id == null) {
            require(checks.isEmpty(), "约束检查缺少任务上下文");
            return NONE;
        }
        var task = tasks.find(id).orElseThrow(() -> new IllegalArgumentException("约束检查缺少任务上下文")).context();
        Set<String> known = task.constraints().stream().map(Constraint::id).collect(Collectors.toSet());
        var references = new HashSet<String>();
        references.add(proof.end().path("outputRef").textValue());
        proof.tools().forEach(tool -> {
            references.add(tool.data().path("inputRef").textValue());
            if (tool.data().path("successful").asBoolean()) references.add(tool.data().path("outputRef").textValue());
        });
        for (Check check : checks) {
            require(known.contains(check.constraintId()), "约束检查引用了未声明的约束");
            require(check.evidenceRef() == null || references.contains(check.evidenceRef()), "约束检查未关联真实执行引用");
        }
        return new MemoryTaskEvidence(id, task.task().summary(), task.constraints(), checks);
    }

    Set<Code> required() { return codes(Level.REQUIRED); }

    private Set<Code> codes(Level level) {
        return constraints.stream().filter(item -> item.level() == level).map(Constraint::code).collect(Collectors.toSet());
    }

    String fingerprint() {
        return constraints.stream().map(item -> item.level().name() + ":" + item.code().name()).sorted()
                .collect(Collectors.joining(","));
    }

    boolean requiredPassed() {
        return passed(Level.REQUIRED).containsAll(required());
    }

    List<String> verifiedPreferences() {
        return passed(Level.PREFERENCE).stream().map(Code::name).sorted().toList();
    }

    private Set<Code> passed(Level level) {
        Map<String, Check> outcomes = checks.stream().collect(Collectors.toMap(Check::constraintId, Function.identity()));
        return constraints.stream().filter(item -> item.level() == level && outcomes.containsKey(item.id())
                && outcomes.get(item.id()).outcome() == Outcome.PASSED).map(Constraint::code).collect(Collectors.toSet());
    }

    boolean matchesPlatformResult(SkillModels.Run run) {
        Set<Code> verified = passed(Level.REQUIRED);
        if (!verified.contains(Code.PRESERVE_LINE_BREAKS) && !verified.contains(Code.COLLAPSE_LINE_BREAKS)) return true;
        String input = run.input == null ? null : run.input.path("text").textValue();
        String output = run.output == null ? null : run.output.path("text").textValue();
        if (input == null || output == null) return true; // Other tools use their registered host validator.
        var before = LINE_BREAK.matcher(input).results().map(match -> match.group()).toList();
        var after = LINE_BREAK.matcher(output).results().map(match -> match.group()).toList();
        return !before.isEmpty() && (verified.contains(Code.PRESERVE_LINE_BREAKS) ? before.equals(after) : after.isEmpty());
    }

    static boolean conflict(Set<Code> first, Set<Code> second) {
        return first.contains(Code.PRESERVE_LINE_BREAKS) && second.contains(Code.COLLAPSE_LINE_BREAKS)
                || first.contains(Code.COLLAPSE_LINE_BREAKS) && second.contains(Code.PRESERVE_LINE_BREAKS)
                || first.contains(Code.ATTACHMENT_ONLY) && second.contains(Code.KNOWLEDGE_BASE_REQUIRED)
                || first.contains(Code.KNOWLEDGE_BASE_REQUIRED) && second.contains(Code.ATTACHMENT_ONLY);
    }
}
