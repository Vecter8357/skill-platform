package com.melon.skill.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.melon.skill.storage.SkillStore;
import com.melon.skill.support.Digests;
import jakarta.annotation.PostConstruct;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static com.melon.skill.support.Checks.require;
import static com.melon.skill.workflow.SkillGraph.*;
import static com.melon.skill.workflow.SkillModels.*;
/**
 * Skill 执行引擎，按工作流依赖执行节点，处理审批、重试、结果保存和失败状态。
 */

@Service
public final class SkillRuns {
    private final SkillStore store;
    private final SkillRegistry registry;
    private final SkillCapabilities capabilities;
    private final SkillMatcher matcher;

    SkillRuns(SkillStore store, SkillRegistry registry, SkillCapabilities capabilities, SkillMatcher matcher) {
        this.store = store;
        this.registry = registry;
        this.capabilities = capabilities;
        this.matcher = matcher;
    }

    RunView enqueue(ExecutionRequest request) {
        return enqueue(request, null);
    }

    public RunView enqueue(ExecutionRequest request, String owner) {
        SkillLearning.identifier(request.requestId());
        slug(request.id());
        require(request.version() > 0 && request.input() != null && request.input().isObject(), "无效的版本或运行输入");
        if (request.automatic()) slug(request.intent());
        if (request.trace() != null) request.trace().validate();
        String digest = Digests.sha256(store.bytes(Map.of("skill", request.id(), "version", request.version(),
                "automatic", request.automatic(), "intent", request.intent() == null ? "" : request.intent(),
                "input", canonical(request.input()))));
        // 同一次请求同时绑定执行参数、调用方和轨迹，重试返回现有运行。
        return store.transaction(() -> {
            var existing = store.get("request", request.requestId(), 0, String.class);
            if (existing.isPresent()) {
                Run previous = get(existing.get());
                require(digest.equals(previous.requestDigest), "请求 ID 已用于不同的执行参数");
                require(owner == null || owner.equals(previous.owner), "请求 ID 已用于其他执行");
                require(Objects.equals(previous.traceBinding, request.trace()), "请求 ID 已绑定其他轨迹");
                return RunView.of(previous);
            }
            Ref ref = new Ref(request.id(), request.version());
            Definition definition = registry.activeDefinition(ref);
            validate(request.input(), definition.inputSchema());
            var inspection = registry.inspect(definition, registry::activeDefinition, true);
            require(owner == null || inspection.readOnly(), "外部调用仅支持只读 Skill");
            if (request.automatic()) checkMatch(request.intent(), request.input(), ref);
            Run run = new Run();
            run.id = UUID.randomUUID().toString();
            run.skill = ref;
            run.requestId = request.requestId();
            run.requestDigest = digest;
            run.owner = owner;
            run.traceBinding = request.trace();
            run.automatic = request.automatic();
            run.intent = request.intent();
            run.status = RunStatus.QUEUED;
            run.input = request.input();
            store.save("request", run.requestId, 0, run.id);
            save(run);
            return RunView.of(run);
        });
    }

    private void checkMatch(String intent, JsonNode input, Ref ref) {
        List<Match> matches = matcher.match(intent, input);
        require(!matches.isEmpty() && "AUTO".equals(matches.getFirst().decision())
                && matches.getFirst().id().equals(ref.id()) && matches.getFirst().version() == ref.version(),
                "请求当前不符合自动触发条件");
    }

    public Run get(String id) {
        return store.get("run", id, 0, Run.class).orElseThrow(() -> new IllegalArgumentException("执行记录不存在"));
    }

    List<RunView> list() {
        return store.list("run", Run.class).stream().map(RunView::of).toList();
    }

    RunView approve(String id, String digest, boolean confirmed) {
        return store.transaction(() -> {
            Run run = get(id);
            require(run.status == RunStatus.AWAITING_APPROVAL && run.approval != null, "执行当前没有待审批操作");
            require(run.approval.digest().equals(digest), "审批内容已变更");
            require(!confirmed || java.time.Instant.now().isBefore(run.approval.expiresAt()), "审批已过期，请重新运行");
            run.approvedDigest = confirmed ? digest : null;
            run.approvedUntil = confirmed ? run.approval.expiresAt() : null;
            run.approval = null;
            run.status = confirmed ? RunStatus.QUEUED : RunStatus.FAILED;
            if (!confirmed) run.failure = "操作已被拒绝";
            save(run);
            return RunView.of(run);
        });
    }

    @PostConstruct
    void recover() {
        for (Run run : store.list("run", Run.class)) {
            if (run.status == RunStatus.RUNNING) {
                fail(run, "服务在执行期间中断，请核对未确认的外部结果");
            }
        }
    }

    @Scheduled(fixedDelay = 200)
    void process() {
        Run run = store.transaction(() -> {
            Run queued = store.byLifecycle("run", "QUEUED", 1, Run.class).stream().findFirst().orElse(null);
            if (queued == null) return null;
            queued.status = RunStatus.RUNNING;
            save(queued);
            return queued;
        });
        if (run == null) return;
        try {
            Definition definition = registry.activeDefinition(run.skill);
            if (run.automatic && !registry.get(run.skill).autoEnabled()) {
                fail(run, "自动触发已暂停，排队请求未执行", false);
                return;
            }
            registry.inspect(definition, registry::activeDefinition, true);
            if (run.automatic) checkMatch(run.intent, run.input, run.skill);
            long deadline = System.nanoTime() + java.time.Duration.ofMinutes(2).toNanos();
            run.output = execute(run, definition, run.input, "", new ArrayList<>(), deadline);
            run.status = RunStatus.COMPLETED;
            save(run);
        } catch (ApprovalRequired pause) {
            run.approval = pause.approval;
            run.status = RunStatus.AWAITING_APPROVAL;
            save(run);
        } catch (IllegalArgumentException failure) {
            fail(run, failure.getMessage());
        } catch (RuntimeException failure) {
            fail(run, "执行发生内部错误，请核对已派发节点");
        }
    }

    private JsonNode execute(Run run, Definition definition, JsonNode input, String prefix, List<String> stack, long deadline) {
        require(stack.size() < SkillRegistry.MAX_DEPTH && !stack.contains(definition.id()), "当前调用链存在重复或超出深度");
        stack.add(definition.id());
        validate(input, definition.inputSchema());
        Map<String, JsonNode> local = new HashMap<>();
        for (Node node : compile(definition)) {
            require(System.nanoTime() < deadline, "DAG 执行超时");
            registry.activeDefinition(run.skill);
            registry.activeDefinition(new Ref(definition.id(), definition.version()));
            if (run.automatic) require(registry.get(run.skill).autoEnabled(), "自动触发已暂停");
            String key = prefix + node.id();
            JsonNode completed = run.checkpoints.get(key);
            if (completed != null) {
                local.put(node.id(), completed);
                continue;
            }

            JsonNode result;
            boolean skip = node.when() != null && !resolve(node.when(), input, local).asBoolean(false);
            if (skip) {
                result = NullNode.instance;
            } else {
                JsonNode args = resolve(node.bindings(), input, local);
                if (node.kind() == Kind.SKILL) {
                    Definition child = registry.activeDefinition(new Ref(node.target(), node.version()));
                    result = execute(run, child, args, key + "/", stack, deadline);
                } else {
                    result = invoke(run, node, key, args);
                }
            }
            local.put(node.id(), result);
            run.checkpoints.put(key, result);
            save(run);
        }
        stack.removeLast();
        JsonNode result = resolve(definition.workflow().output(), input, local);
        validate(result, definition.outputSchema());
        return result;
    }

    private JsonNode invoke(Run run, Node node, String key, JsonNode args) {
        Capability current = capabilities.requireEnabled(node);
        validate(args, current.inputSchema());
        boolean readOnly = node.effect() == Effect.READ_ONLY;
        boolean approved = false;
        if (!readOnly) {
            require(run.owner == null, "外部调用仅支持只读 Skill");
            require(!run.automatic, "自动执行禁止调用副作用能力");
            String digest = Digests.sha256(store.bytes(List.of(run.id, run.skill, key, node.target(),
                    node.version(), node.effect(), canonical(args))));
            approved = digest.equals(run.approvedDigest) && run.approvedUntil != null && java.time.Instant.now().isBefore(run.approvedUntil);
            if (!approved) throw new ApprovalRequired(new Approval(key, node.target(), node.effect(), digest, args,
                    java.time.Instant.now().plusSeconds(900)));
            run.approvedDigest = null;
            run.approvedUntil = null;
            save(run);
        }
        run.hasDispatched = true;
        save(run);
        return capabilities.invoke(node, args, approved, run.id + ":" + key);
    }

    private void fail(Run run, String message) {
        fail(run, message, true);
    }

    private void fail(Run run, String message, boolean countAutomatic) {
        store.transaction(() -> {
            run.status = RunStatus.FAILED;
            run.failure = message;
            run.approval = null;
            run.approvedDigest = null;
            run.approvedUntil = null;
            save(run);
            if (run.automatic && countAutomatic && run.hasDispatched) registry.automaticFailure(run.skill);
            return null;
        });
    }

    private void save(Run run) {
        store.save("run", run.id, 0, run, run.status.name());
    }

    private static final class ApprovalRequired extends RuntimeException {
        private final Approval approval;

        private ApprovalRequired(Approval approval) {
            this.approval = approval;
        }
    }
}
