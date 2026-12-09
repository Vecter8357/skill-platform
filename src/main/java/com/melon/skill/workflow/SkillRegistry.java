package com.melon.skill.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.melon.skill.storage.SkillStore;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static com.melon.skill.support.Checks.require;
import static com.melon.skill.workflow.SkillGraph.*;
import static com.melon.skill.workflow.SkillModels.*;
/**
 * Skill 注册表，管理技能版本、状态、可执行性和最新活动版本。
 */

@Service
public final class SkillRegistry {
    static final int MAX_DEPTH = 3;
    private final SkillStore store;
    private final SkillCapabilities capabilities;
    private volatile Map<String, Version> activeLatestCache;

    SkillRegistry(SkillStore store, SkillCapabilities capabilities) {
        this.store = store;
        this.capabilities = capabilities;
        refreshActiveLatest();
    }

    public Version get(Ref ref) {
        return store.get("version", ref.id(), ref.version(), Version.class)
                .orElseThrow(() -> new IllegalArgumentException("Skill 版本不存在 " + ref.id() + " v" + ref.version()));
    }

    public List<Version> versions() {
        return store.list("version", Version.class);
    }

    public Collection<Version> activeLatestVersions() {
        return activeLatestCache.values();
    }

    public void refreshActiveLatest() {
        Map<String, Version> latest = new HashMap<>();
        for (Version version : versions()) {
            if (version.status() == Status.ACTIVE) {
                latest.merge(version.definition().id(), version,
                        (a, b) -> a.definition().version() >= b.definition().version() ? a : b);
            }
        }
        this.activeLatestCache = Map.copyOf(latest);
    }

    List<SkillView> list() {
        return versions().stream().map(this::view).toList();
    }

    /** 展示持久化状态，以及根据当前依赖重新计算的可执行状态。 */
    public SkillView view(Version version) {
        String blocked = null;
        boolean readOnly = false;
        if (version.status() == Status.ACTIVE) {
            try {
                readOnly = inspect(version.definition(), this::activeDefinition, true).readOnly();
            } catch (IllegalArgumentException unavailable) {
                blocked = unavailable.getMessage();
            }
        }
        return new SkillView(version.definition(), version.status(), version.status() == Status.ACTIVE && blocked == null,
                readOnly, version.autoEnabled(), version.automaticFailures(), blocked);
    }

    public Definition activeDefinition(Ref ref) {
        Version version = get(ref);
        require(version.status() == Status.ACTIVE, "Skill 版本未启用 " + ref.id() + " v" + ref.version());
        return version.definition();
    }

    Version save(Definition definition, Status status) {
        return save(new Version(definition, status, false, 0));
    }

    private Version save(Version version) {
        Definition definition = version.definition();
        store.save("version", definition.id(), definition.version(), version);
        refreshActiveLatest();
        return version;
    }

    SkillView publish(Ref ref) {
        return transition(ref, true);
    }

    SkillView disable(Ref ref) {
        return transition(ref, false);
    }

    private SkillView transition(Ref ref, boolean active) {
        Version result = store.transaction(() -> {
            Version existing = get(ref);
            if (active && existing.status() == Status.ACTIVE) return existing;
            if (active) inspect(existing.definition(), this::activeDefinition, true);
            return save(existing.definition(), active ? Status.ACTIVE : Status.DISABLED);
        });
        return view(result);
    }

    SkillView setAuto(Ref ref, boolean enabled) {
        Version version = store.transaction(() -> {
            Definition def = activeDefinition(ref);
            if (enabled) require(inspect(def, this::activeDefinition, true).readOnly(), "只有全链路只读 Skill 支持自动触发");
            return save(new Version(def, Status.ACTIVE, enabled, 0));
        });
        return view(version);
    }

    void automaticFailure(Ref ref) {
        Version version = get(ref);
        if (version.status() == Status.ACTIVE && version.autoEnabled()) {
            int failures = version.automaticFailures() + 1;
            save(new Version(version.definition(), Status.ACTIVE, failures < 2, failures));
        }
    }

    SkillView revise(Ref previous, Definition submitted) {
        Version created = store.transaction(() -> {
            Definition base = get(previous).definition();
            int next = versions().stream().map(Version::definition).filter(item -> item.id().equals(base.id()))
                    .mapToInt(Definition::version).max().orElseThrow() + 1;
            Definition revision = new Definition(base.id(), next, submitted.intent(),
                    submitted.inputSchema(), submitted.outputSchema(), submitted.workflow());
            var before = inspect(base, child -> get(child).definition(), false).permissions();
            var after = inspect(revision, child -> get(child).definition(), false).permissions();
            require(before.containsAll(after), "修订版本扩大了创建时的能力范围");
            return save(revision, Status.DRAFT);
        });
        return view(created);
    }

    Inspection inspect(Definition definition, Function<Ref, Definition> resolve, boolean live) {
        Map<Ref, Definition> closure = new LinkedHashMap<>();
        Set<Permission> permissions = new HashSet<>();
        boolean readOnly = visit(definition, resolve, live, new ArrayList<>(), closure, permissions, new int[1]);
        return new Inspection(readOnly, Set.copyOf(permissions), Map.copyOf(closure));
    }

    private boolean visit(Definition definition, Function<Ref, Definition> resolve, boolean live,
                          List<String> stack, Map<Ref, Definition> closure, Set<Permission> permissions, int[] nodes) {
        require(stack.size() < MAX_DEPTH && !stack.contains(definition.id()), "超过 Skill 嵌套深度或存在循环依赖");
        stack.add(definition.id());
        closure.put(new Ref(definition.id(), definition.version()), definition);
        boolean readOnly = true;
        for (Node node : compile(definition)) {
            require(++nodes[0] <= 96, "超出整个调用链的节点预算");
            if (node.kind() == Kind.CAPABILITY) {
                permissions.add(new Permission(node.target(), node.version(), node.effect()));
                if (live) checkArguments(node, capabilities.requireEnabled(node).inputSchema());
                readOnly &= node.effect() == Effect.READ_ONLY;
            } else {
                Definition child = resolve.apply(new Ref(node.target(), node.version()));
                if (live) checkArguments(node, child.inputSchema());
                boolean childReadOnly = visit(child, resolve, live, stack, closure, permissions, nodes);
                require(childReadOnly == (node.effect() == Effect.READ_ONLY), "子 Skill 的只读声明与实际流程不一致");
                readOnly &= childReadOnly;
            }
        }
        stack.removeLast();
        return readOnly;
    }

    private void checkArguments(Node node, JsonNode schema) {
        schema.path("required").forEach(field -> require(node.bindings().containsKey(field.asText()), "节点缺少必填参数映射 " + node.id()));
        require(node.bindings().keySet().stream().allMatch(schema.path("properties")::has), "节点存在未知参数映射 " + node.id());
    }

    record Inspection(boolean readOnly, Set<Permission> permissions, Map<Ref, Definition> closure) {}
    record Permission(String capability, int version, Effect effect) {}
}
