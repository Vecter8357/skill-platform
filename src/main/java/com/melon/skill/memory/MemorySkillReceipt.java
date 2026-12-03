package com.melon.skill.memory;

import com.melon.skill.access.MemoryAccess;
import com.melon.skill.workflow.SkillModels.Run;
import com.melon.skill.workflow.SkillModels.TraceBinding;
import com.melon.skill.workflow.SkillRuns;

import java.util.List;

import static com.melon.skill.memory.MemoryTrace.Type.SKILL_RESULT;
import static com.melon.skill.memory.MemoryTrace.Type.SKILL_STARTED;
import static com.melon.skill.support.Checks.require;
import static com.melon.skill.support.Checks.traceIdentifier;

/** 离线学习与回放共用的脚本回执校验，运行状态由平台记录提供。 */
final class MemorySkillReceipt {
    private MemorySkillReceipt() {}

    static Run resolve(MemoryTraceStore.Trace trace, List<MemoryTrace> script, String invocation, SkillRuns runs,
                       String scriptToken) {
        var matching = script.stream().filter(event -> invocation.equals(event.data().path("invocationId").asText())).toList();
        var started = matching.stream().filter(event -> event.type() == SKILL_STARTED).toList();
        var results = matching.stream().filter(event -> event.type() == SKILL_RESULT).toList();
        if (started.isEmpty() || results.isEmpty()) return null;
        require(started.size() == 1 && results.size() == 1, "Skill 执行回执重复");

        String runId = results.getFirst().data().path("skillRunId").textValue();
        traceIdentifier(runId);
        var run = runs.get(runId);
        var begin = started.getFirst().data();
        require(new TraceBinding(trace.id(), trace.root(), invocation).equals(run.traceBinding)
                && scriptToken != null && !scriptToken.isBlank()
                && MemoryAccess.owner("Bearer " + scriptToken).equals(run.owner), "平台运行未绑定该上报方和轨迹");
        require(run.skill.id().equals(begin.path("skillId").asText())
                && run.skill.version() == begin.path("version").asInt()
                && run.requestId.equals(begin.path("requestId").asText()), "Skill 执行回执无法对齐");
        return run;
    }
}
