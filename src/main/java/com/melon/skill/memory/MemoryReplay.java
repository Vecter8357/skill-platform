package com.melon.skill.memory;

import com.melon.skill.config.MemorySettings;
import com.melon.skill.storage.SkillStore;
import com.melon.skill.support.Checks;
import com.melon.skill.support.Digests;
import com.melon.skill.workflow.SkillModels;
import com.melon.skill.workflow.SkillRuns;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static com.melon.skill.memory.MemoryRecords.*;
import static com.melon.skill.support.Checks.require;
import static com.melon.skill.support.Checks.traceIdentifier;
/**
 * 经验回放服务，对比基线轨迹与应用经验后的执行结果，验证候选经验是否有效。
 */

@Component
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
final class MemoryReplay {
    record Case(String fixtureId, boolean applicable, String baselineTraceId, String memoryTraceId,
                List<String> expectedTools) {}
    record Run(String traceId, int revision, String root, String inputDigest, String model,
               String toolsetDigest, boolean passed, List<String> tools, int failedCalls, long durationMillis,
               MemoryTaskEvidence task, boolean constraintsPassed, String memoryDigest) {}
    record Pair(String fixtureId, boolean applicable, List<String> expectedTools, Run baseline, Run memory) {}
    record Report(String id, String candidateId, boolean passed, int cases, int baselinePassed, int memoryPassed,
                  int baselineToolCorrect, int memoryToolCorrect, int baselineCalls, int memoryCalls,
                  int baselineFailedCalls, int memoryFailedCalls, long baselineMillis, long memoryMillis,
                  List<Pair> evidence) {}

    private final MemoryTraceStore traces;
    private final MemorySettings settings;
    private final SkillStore store;
    private final SkillRuns runs;
    private final MemoryTaskInbox tasks;

    MemoryReplay(MemoryTraceStore traces, MemorySettings settings, SkillStore store, SkillRuns runs, MemoryTaskInbox tasks) {
        this.traces = traces;
        this.settings = settings;
        this.store = store;
        this.runs = runs;
        this.tasks = tasks;
    }

    Report evaluate(Candidate candidate, List<Case> cases) {
        require(cases != null && cases.size() >= 2 && cases.size() <= 100, "回放需要两个以上的独立用例");
        Set<String> sourceDigests = candidate.evidence().stream().map(Sample::inputDigest).collect(Collectors.toSet());
        require(!sourceDigests.contains(null) && !sourceDigests.contains(""), "候选缺少训练输入摘要，请重新生成");
        Set<String> sourceRoots = candidate.evidence().stream().map(Sample::root).collect(Collectors.toSet());
        Set<String> fixtureIds = new HashSet<>(), inputDigests = new HashSet<>(), traceIds = new HashSet<>();
        List<Pair> evidence = new ArrayList<>();
        for (Case item : cases) {
            require(item != null && item.expectedTools() != null && item.expectedTools().size() <= 64, "无效的回放用例");
            item.expectedTools().forEach(Checks::traceIdentifier);
            traceIdentifier(item.fixtureId());
            require(fixtureIds.add(item.fixtureId()) && !sourceRoots.contains(item.fixtureId()), "回放用例重复或属于总结样本");
            require(item.baselineTraceId() != null && item.memoryTraceId() != null
                    && traceIds.add(item.baselineTraceId()) && traceIds.add(item.memoryTraceId()), "不得复用回放运行");
            Run baseline = execution(candidate, item.baselineTraceId(), "BASELINE");
            Run memory = execution(candidate, item.memoryTraceId(), "WITH_MEMORY");
            if (candidate.revision() != null) {
                String expectedDigest = item.applicable() ? candidate.revision().memoryDigest() : null;
                require(baseline.memoryDigest() == null && Objects.equals(memory.memoryDigest(), expectedDigest),
                        "修订回放没有按用例适用性注入指定经验");
            }
            require(baseline.inputDigest().equals(memory.inputDigest()) && baseline.model().equals(memory.model())
                    && baseline.toolsetDigest().equals(memory.toolsetDigest()), "两组回放必须使用相同输入、模型和工具配置");
            require(baseline.task().fingerprint().equals(memory.task().fingerprint()), "两组回放必须使用相同的任务约束");
            require(!item.applicable() || memory.task().required().containsAll(candidate.requiredConstraints()),
                    "适用回放缺少候选经验的已验证约束");
            require(!sourceRoots.contains(baseline.root()) && !sourceRoots.contains(memory.root())
                    && !sourceDigests.contains(baseline.inputDigest())
                    && inputDigests.add(baseline.inputDigest() + "|" + baseline.task().fingerprint()),
                    "回放输入重复或已参与总结");
            evidence.add(new Pair(item.fixtureId(), item.applicable(), List.copyOf(item.expectedTools()), baseline, memory));
        }
        require(evidence.stream().anyMatch(Pair::applicable) && evidence.stream().anyMatch(item -> !item.applicable()),
                "回放需要覆盖适用和不适用任务");
        if (candidate.requiredConstraints().stream().anyMatch(code ->
                MemoryTaskEvidence.conflict(Set.of(code), Set.of(MemoryTaskContext.Code.values())))) {
            require(evidence.stream().anyMatch(item -> !item.applicable()
                            && MemoryTaskEvidence.conflict(candidate.requiredConstraints(), item.memory().task().required())),
                    "回放需要覆盖相反的硬性约束");
        }
        int basePassed = (int) evidence.stream().filter(item -> item.baseline().passed()).count();
        int memoryPassed = (int) evidence.stream().filter(item -> item.memory().passed()).count();
        int baseTools = (int) evidence.stream().filter(item -> item.baseline().tools().equals(item.expectedTools())).count();
        int memoryTools = (int) evidence.stream().filter(item -> item.memory().tools().equals(item.expectedTools())).count();
        boolean passed = evidence.stream().anyMatch(item -> item.applicable() && item.memory().passed()
                && item.memory().tools().equals(item.expectedTools()))
                && evidence.stream().allMatch(item -> item.memory().constraintsPassed())
                && evidence.stream().allMatch(item -> item.applicable()
                ? (!item.baseline().passed() || item.memory().passed())
                    && (!item.baseline().tools().equals(item.expectedTools()) || item.memory().tools().equals(item.expectedTools()))
                    && item.memory().failedCalls() <= item.baseline().failedCalls()
                : item.memory().passed() && item.memory().tools().equals(item.expectedTools()) && item.memory().failedCalls() == 0);
        String id = "replay-" + Digests.sha256(store.bytes(List.of(candidate.id(), evidence)));
        var report = new Report(id, candidate.id(), passed, cases.size(), basePassed, memoryPassed, baseTools, memoryTools,
                evidence.stream().mapToInt(item -> item.baseline().tools().size()).sum(),
                evidence.stream().mapToInt(item -> item.memory().tools().size()).sum(),
                evidence.stream().mapToInt(item -> item.baseline().failedCalls()).sum(),
                evidence.stream().mapToInt(item -> item.memory().failedCalls()).sum(),
                evidence.stream().mapToLong(item -> item.baseline().durationMillis()).sum(),
                evidence.stream().mapToLong(item -> item.memory().durationMillis()).sum(), List.copyOf(evidence));
        return store.transaction(() -> {
            require(current(report), "回放轨迹已变更");
            store.save("memory-replay-report", id, 0, report);
            return report;
        });
    }

    Report report(String id) {
        return store.get("memory-replay-report", id, 0, Report.class).orElse(null);
    }

    boolean current(Report report) {
        return report.evidence().stream().allMatch(item -> current(item.baseline()) && current(item.memory()));
    }

    private boolean current(Run source) {
        var trace = traces.find(source.traceId());
        return trace != null && trace.revision() == source.revision() && !"REVOKED".equals(trace.state());
    }

    private Run execution(Candidate candidate, String traceId, String mode) {
        traceIdentifier(traceId);
        var trace = traces.find(traceId);
        require(trace != null && !"REVOKED".equals(trace.state()) && candidate.intent().equals(trace.intent()),
                "回放轨迹不可用或任务意图不匹配");
        var events = traces.events(traceId);
        MemoryTraceProof proof = MemoryTraceProof.read(events);
        require(proof != null && mode.equals(proof.start().path("replayMode").asText())
                && candidate.id().equals(proof.start().path("candidateId").asText()), "回放轨迹没有绑定该候选及测试组");
        require(proof.end().path("durationMillis").isIntegralNumber()
                && Objects.equals(settings.validators().get(trace.intent()), proof.end().path("validator").textValue())
                && proof.end().path("validator").isTextual(), "回放缺少配置的业务校验或运行耗时");
        var task = MemoryTaskEvidence.read(proof, tasks);
        // The host reports the hash of the memory sent in the actual model requests.
        var requests = events.stream().filter(entry -> "HOST".equals(entry.role())).map(MemoryTraceStore.Entry::event)
                .filter(event -> event.type() == MemoryTrace.Type.MODEL_REQUEST).toList();
        String injected = requests.getFirst().data().path("memoryDigest").textValue();
        require(requests.stream().allMatch(event -> Objects.equals(event.data().path("memoryDigest").textValue(), injected)),
                "回放各轮注入的经验不一致");
        var skillRuns = verifyInvocations(trace, proof, events);
        boolean constraintsPassed = task.requiredPassed() && (proof.tools().size() != 1 || skillRuns.size() != 1
                || task.matchesPlatformResult(skillRuns.getFirst()));
        List<String> tools = proof.tools().stream().map(event -> event.data().path("capabilityId").asText()).toList();
        // The replay host attests the business result. Tool selection and counts are derived from paired events.
        boolean passed = proof.modelSucceeded() && "COMPLETED".equals(proof.end().path("status").asText())
                && proof.end().path("validated").asBoolean() && constraintsPassed;
        return new Run(trace.id(), trace.revision(), trace.root(), proof.start().path("inputDigest").asText(),
                proof.start().path("model").asText(), proof.start().path("toolsetDigest").asText(), passed, tools,
                (int) proof.tools().stream().filter(event -> !event.data().path("successful").asBoolean()).count(),
                proof.end().path("durationMillis").asLong(), task, constraintsPassed, injected);
    }

    private List<SkillModels.Run> verifyInvocations(MemoryTraceStore.Trace trace, MemoryTraceProof proof, List<MemoryTraceStore.Entry> events) {
        Set<String> expected = new HashSet<>(), observed = new HashSet<>();
        proof.end().path("expectedInvocations").forEach(id -> require(expected.add(id.asText()), "回放重复声明同一次脚本调用"));
        var script = events.stream().filter(entry -> "SCRIPT".equals(entry.role())).map(MemoryTraceStore.Entry::event).toList();
        List<SkillModels.Run> confirmed = new ArrayList<>();
        for (var tool : proof.tools()) {
            String invocation = tool.data().path("invocationId").textValue();
            if (invocation == null) continue;
            require(expected.contains(invocation) && observed.add(invocation), "回放脚本调用没有唯一绑定");
            var run = MemorySkillReceipt.resolve(trace, script, invocation, runs);
            require(run != null, "回放缺少平台执行回执");
            require(run.status == (tool.data().path("successful").asBoolean()
                    ? SkillModels.RunStatus.COMPLETED : SkillModels.RunStatus.FAILED), "回放脚本结果无法与平台运行核对");
            confirmed.add(run);
        }
        require(observed.equals(expected), "回放缺少宿主工具结果");
        return confirmed;
    }
}
