package com.melon.skill.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.melon.skill.config.MemorySettings;
import com.melon.skill.storage.SkillStore;
import com.melon.skill.support.Digests;
import com.melon.skill.workflow.SkillGraph;
import com.melon.skill.workflow.SkillModels;
import com.melon.skill.workflow.SkillRegistry;
import com.melon.skill.workflow.SkillRuns;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static com.melon.skill.memory.MemoryRecords.*;
import static com.melon.skill.memory.MemoryTrace.Type.*;
import static com.melon.skill.support.Checks.require;
/**
 * Memory 批处理器，将已验证的轨迹归并为候选经验，并负责等待、接受和拒绝状态转换。
 */

@Component
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
final class MemoryBatchProcessor {
    private static final Logger log = LoggerFactory.getLogger(MemoryBatchProcessor.class);
    private final MemorySettings settings;
    private final SkillStore store;
    private final MemoryTraceStore traces;
    private final MemoryWorkStore work;
    private final MemoryModel model;
    private final SkillRuns runs;
    private final SkillRegistry registry;
    private final MemoryTaskInbox tasks;
    private final AtomicBoolean running = new AtomicBoolean();
    @Value("${skill-platform.memory.revision-enabled:false}")
    private boolean revisionEnabled;
    private static final String REVISION_POLICY = "observed-path-v1";

    MemoryBatchProcessor(MemorySettings settings, SkillStore store, MemoryTraceStore traces, MemoryWorkStore work,
                         MemoryModel model, SkillRuns runs, SkillRegistry registry, MemoryTaskInbox tasks) {
        this.settings = settings;
        this.store = store;
        this.traces = traces;
        this.work = work;
        this.model = model;
        this.runs = runs;
        this.registry = registry;
        this.tasks = tasks;
    }

    @Scheduled(initialDelayString = "${skill-platform.memory.schedule-ms:86400000}",
            fixedDelayString = "${skill-platform.memory.schedule-ms:86400000}")
    void scheduled() {
        process();
    }

    boolean process() {
        if (!store.transaction(() -> running.compareAndSet(false, true))) return false;
        try {
            List<MemoryTraceStore.Trace> pending = traces.pending(Instant.now().minus(settings.settleDelay()), settings.batchSize());
            for (var trace : pending) {
                try {
                    Result result = prepare(trace, traces.events(trace.id()));
                    store.transaction(() -> {
                        if (traces.state(trace, result.state()) && result.sample() != null && !work.sample(result.sample())) {
                            traces.state(trace, "REJECTED");
                        }
                        return null;
                    });
                } catch (IllegalArgumentException invalid) {
                    traces.state(trace, "REJECTED");
                }
            }
            int attempted = 0;
            for (String group : work.readyGroups(settings.minSamples())) {
                if (attempted == settings.batchSize()) break;
                List<Sample> samples = work.currentSamples(group, Math.min(20, settings.minSamples() + 2));
                if (samples.size() < settings.minSamples()) continue;
                String key = "mem-" + Digests.sha256(store.bytes(List.of("memory-policy-v1", group,
                        samples.stream().map(sample -> List.of(sample.traceId(), sample.traceRevision())).toList())));
                String revisionKey = "mem-" + Digests.sha256(store.bytes(List.of(REVISION_POLICY, key, model.modelName())));
                boolean createBase = !work.attempted(key);
                boolean createRevision = revisionEnabled && !work.attempted(revisionKey);
                if (!createBase && (!createRevision || work.get(key) == null)) continue;
                attempted++;
                try {
                    if (createBase) storeCandidate(key, group, samples, () -> candidate(key, group, samples));
                    Candidate base = createRevision ? work.get(key) : null;
                    if (base != null) storeCandidate(revisionKey, group, samples, () -> revise(revisionKey, base));
                } catch (RestClientException unavailable) {
                    if (unavailable instanceof RestClientResponseException response) {
                        log.warn("离线经验模型请求返回 HTTP {}，本批次将在下次重试", response.getStatusCode().value());
                    } else {
                        log.warn("离线经验模型连接异常，本批次将在下次重试");
                    }
                    break;
                }
            }
            return true;
        } finally {
            running.set(false);
        }
    }

    boolean busy() { return running.get(); }

    private void storeCandidate(String key, String group, List<Sample> samples, java.util.function.Supplier<Candidate> generate) {
        Candidate candidate;
        try {
            candidate = generate.get();
        } catch (IllegalArgumentException unsafe) {
            log.info("经验候选 {} 未通过校验：{}", key, unsafe.getMessage());
            candidate = null;
        }
        Candidate result = candidate;
        store.transaction(() -> {
            if (!work.attempted(key) && samples.stream().allMatch(work::current)) work.candidate(key, group, result);
            return null;
        });
    }

    private Result prepare(MemoryTraceStore.Trace trace, List<MemoryTraceStore.Entry> entries) {
        List<MemoryTrace> host = entries.stream().filter(entry -> entry.role().equals("HOST"))
                .map(MemoryTraceStore.Entry::event).toList();
        List<MemoryTrace> script = entries.stream().filter(entry -> entry.role().equals("SCRIPT"))
                .map(MemoryTraceStore.Entry::event).toList();
        List<MemoryTrace> receipts = script.stream().filter(event -> event.type() == SKILL_RESULT).toList();
        if (!host.isEmpty()) {
            MemoryTraceProof proof = MemoryTraceProof.read(entries);
            if (proof == null) return waiting(trace);
            if (proof.start().has("replayMode")) return new Result("REPLAY", null);
            JsonNode end = proof.end();
            if (!proof.start().hasNonNull("inputDigest") || !proof.modelSucceeded()
                    || !"COMPLETED".equals(end.path("status").asText()) || !end.path("validated").asBoolean()
                    || !end.path("validator").asText().equals(settings.validators().get(trace.intent()))) return rejected();
            MemoryTaskEvidence task = MemoryTaskEvidence.read(proof, tasks);
            if (!task.requiredPassed()) return rejected();
            Set<String> expected = IDs(end.path("expectedInvocations"));
            Set<String> observed = receipts.stream().map(e -> e.data().path("invocationId").asText()).collect(Collectors.toSet());
            if (!observed.containsAll(expected)) return waiting(trace);
            List<Step> steps = new ArrayList<>();
            Set<String> executionIds = new java.util.LinkedHashSet<>();
            Set<String> invocations = new java.util.HashSet<>();
            for (MemoryTrace event : proof.tools()) {
                JsonNode data = event.data();
                int round = data.path("round").asInt();
                String invocation = data.path("invocationId").asText();
                if (!invocation.isEmpty()) {
                    require(expected.contains(invocation) && invocations.add(invocation), "宿主调用未声明对应回执或重复");
                    VerifiedSkill verified = verifyScript(trace, script, invocation);
                    if (verified == null) return waiting(trace);
                    require(executionIds.add(verified.runId()), "平台运行在同一任务内重复");
                    if (!data.path("successful").asBoolean()) return rejected();
                    verified.steps().forEach(step -> steps.add(new Step("", round, step.tool(), step.version(), true,
                            step.inputs(), step.outputs(), step.bindings(), data.path("toolCallId").asText(),
                            invocation, verified.runId(), step.nodePath())));
                } else {
                    if (!data.path("capabilityVersion").canConvertToInt()) return rejected();
                    steps.add(step(data));
                }
            }
            if (!expected.equals(invocations)) return rejected();
            if (steps.isEmpty() || steps.size() > 24 || steps.stream().noneMatch(Step::successful)) return rejected();
            if (proof.tools().size() == 1 && executionIds.size() == 1
                    && !task.matchesPlatformResult(runs.get(executionIds.iterator().next()))) return rejected();
            return accepted(trace, null, steps, List.copyOf(executionIds), proof.start().path("inputDigest").asText(), task,
                    proof.start().path("model").textValue());
        }
        if (receipts.isEmpty() || !contiguous(script)) return waiting(trace);
        require(receipts.size() == 1, "脚本轨迹包含多次终态");
        VerifiedSkill success = verifyScript(trace, script, receipts.getFirst().data().path("invocationId").asText());
        if (success == null) return waiting(trace);
        return accepted(trace, success.skill(), success.steps(), List.of(success.runId()), success.inputDigest(), null, null);
    }

    private VerifiedSkill verifyScript(MemoryTraceStore.Trace trace, List<MemoryTrace> script, String invocation) {
        var run = MemorySkillReceipt.resolve(trace, script, invocation, runs);
        if (run == null) return null;
        if (run.status == SkillModels.RunStatus.QUEUED || run.status == SkillModels.RunStatus.RUNNING
                || run.status == SkillModels.RunStatus.AWAITING_APPROVAL) return null;
        require(run.status == SkillModels.RunStatus.COMPLETED
                && registry.view(registry.get(run.skill)).readOnly(), "Skill 运行未生成合格的只读样本");
        List<Step> observed = new ArrayList<>();
        collectRunSteps(run, run.skill, "", observed, 0);
        require(!observed.isEmpty() && observed.size() <= 24, "Skill 缺少已执行的能力证据");
        return new VerifiedSkill(run.id, run.skill, List.copyOf(observed), Digests.sha256(store.bytes(SkillGraph.canonical(run.input))));
    }

    private void collectRunSteps(SkillModels.Run run, SkillModels.Ref ref, String prefix, List<Step> steps, int depth) {
        require(depth < 3, "Skill 样本超出子流程深度");
        var definition = registry.activeDefinition(ref);
        for (var node : SkillGraph.compile(definition)) {
            String key = prefix + node.id();
            JsonNode output = run.checkpoints.get(key);
            if (output == null || output.isNull()) continue;
            if (node.kind() == SkillModels.Kind.SKILL) {
                collectRunSteps(run, new SkillModels.Ref(node.target(), node.version()), key + "/", steps, depth + 1);
            } else {
                require(node.effect() == SkillModels.Effect.READ_ONLY, "样本包含副作用能力");
                steps.add(new Step("", 1, node.target(), node.version(), true,
                        prefix.isEmpty() ? objectTypes(run.input) : Map.of(), objectTypes(output), node.bindings(),
                        null, run.traceBinding.invocationId(), run.id, key));
            }
        }
    }

    private Result accepted(MemoryTraceStore.Trace trace, SkillModels.Ref ref, List<Step> steps, List<String> runIds,
                            String inputDigest, MemoryTaskEvidence task, String sourceModel) {
        List<Object> identity = new ArrayList<>(List.of(trace.intent(), ref == null ? "TASK" : ref,
                steps.stream().map(step -> List.of(step.tool(), step.version())).distinct()
                        .sorted(java.util.Comparator.comparing(Object::toString)).toList()));
        if (task != null && !task.required().isEmpty()) identity.add(task.required().stream().map(Enum::name).sorted().toList());
        String group = Digests.sha256(store.bytes(identity));
        return new Result("SAMPLED", new Sample(group, trace.root(), trace.id(), trace.revision(), trace.intent(), ref, steps,
                runIds, inputDigest, task == MemoryTaskEvidence.NONE ? null : task, sourceModel));
    }

    private Candidate candidate(String id, String group, List<Sample> samples) {
        int[] sequence = {0};
        List<Sample> evidence = samples.stream().map(sample -> new Sample(sample.group(), sample.root(), sample.traceId(),
                sample.traceRevision(), sample.intent(), sample.skill(), sample.steps().stream()
                .map(step -> step.labelled("e" + ++sequence[0])).toList(), sample.skillRunIds(), sample.inputDigest(),
                sample.taskEvidence(), sample.sourceModel())).toList();
        Sample first = evidence.getFirst();
        Set<CapabilityRef> capabilities = first.skill() != null ? Set.of() : evidence.stream().flatMap(s -> s.steps().stream())
                .filter(Step::successful).map(step -> new CapabilityRef(step.tool(), step.version())).collect(Collectors.toSet());
        return new Candidate(id, group, first.intent(), first.skill(), capabilities, evidence,
                model.clean(first.intent(), evidence), null);
    }

    private Candidate revise(String id, Candidate base) {
        List<String> labels = model.revise(base);
        List<Step> steps = observedPath(base, labels);
        // Only executable instructions rendered from observed facts reach the student.
        String condition = base.requiredConstraints().stream().map(Enum::name).sorted().collect(Collectors.joining(", "));
        String scope = condition.isEmpty() ? "Use for this task intent." : "Use only with all required constraints: " + condition + ".";
        List<Rule> rules = steps.stream().map(step -> {
            String parameters = step.bindings().isEmpty() ? "" : " Bind: " + new TreeMap<>(step.bindings()) + ".";
            return new Rule(scope, "Call " + step.tool() + " (v" + step.version() + ")." + parameters, List.of(step.label()));
        }).toList();
        String validation = "Check the final result against the task and its required constraints.";
        String fallback = "If a required step fails or its preconditions are absent, stop following this experience.";
        String memoryText = scope + "\n" + rules.stream().map(Rule::action).collect(Collectors.joining("\n"))
                + "\n" + validation + "\n" + fallback;
        var revision = new Revision(base.id(), model.modelName(), REVISION_POLICY, memoryText,
                Digests.sha256(memoryText.getBytes(StandardCharsets.UTF_8)));
        var draft = new Draft(true, base.intent(), rules, validation, fallback);
        return new Candidate(id, base.group(), base.intent(), base.skill(), base.capabilities(), base.evidence(), draft, revision);
    }

    static List<Step> observedPath(Candidate base, List<String> labels) {
        return base.evidence().stream().map(Sample::steps)
                .filter(steps -> steps.stream().allMatch(Step::successful))
                .filter(steps -> steps.stream().map(Step::label).toList().equals(labels))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("修订必须引用一条完整成功路径及原顺序"));
    }

    private Result waiting(MemoryTraceStore.Trace trace) {
        return new Result(Instant.now().isAfter(trace.updated().plus(settings.incompleteAfter())) ? "INCOMPLETE" : "WAITING", null);
    }

    private static boolean contiguous(List<MemoryTrace> events) {
        Map<String, Integer> sequences = new LinkedHashMap<>();
        for (MemoryTrace event : events) {
            if (event.sequence() != sequences.merge(event.producerId(), 1, Integer::sum)) return false;
        }
        return true;
    }

    private static Set<String> IDs(JsonNode array) {
        Set<String> values = new java.util.HashSet<>();
        array.forEach(node -> values.add(node.asText()));
        return values;
    }

    private static Step step(JsonNode data) {
        return new Step("", data.path("round").asInt(), data.path("capabilityId").asText(),
                data.path("capabilityVersion").asInt(), data.path("successful").asBoolean(),
                shape(data.path("inputFields")), shape(data.path("outputFields")), shape(data.path("bindings")),
                data.path("toolCallId").asText(), null, null, null);
    }

    private static Map<String, String> shape(JsonNode data) {
        Map<String, String> result = new LinkedHashMap<>();
        data.fields().forEachRemaining(field -> result.put(field.getKey(), field.getValue().asText()));
        return result;
    }

    private static Map<String, String> objectTypes(JsonNode value) {
        Map<String, String> types = new LinkedHashMap<>();
        if (value == null || !value.isObject()) return types;
        value.properties().stream().filter(field -> field.getKey().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,119}")
                        && !field.getKey().replaceAll("[^A-Za-z]", "")
                        .matches("(?i).*(authorization|password|token|apikey|secret|credential|cookie|prompt).*"))
                .limit(32).forEach(field -> types.put(field.getKey(), field.getValue().getNodeType().name()));
        return types;
    }

    private static Result rejected() { return new Result("REJECTED", null); }
    private record Result(String state, Sample sample) {}
    private record VerifiedSkill(String runId, SkillModels.Ref skill, List<Step> steps, String inputDigest) {}
}
