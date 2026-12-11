package com.melon.skill.memory;

import com.melon.skill.storage.SkillStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;

import static com.melon.skill.support.Checks.require;

/** 归纳产生的 Agent Skill 版本库。公开目录只读取经管理员确认的版本。 */
@Component
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
public final class AgentSkills {
    private static final String CATEGORY = "agent-skill";
    public enum Status { DRAFT, PUBLISHED }

    public record View(String id, int version, String taskType, String title, String description, String content) {}
    record Source(String traceId, int revision, List<String> legacyCandidates) {}
    record Version(View skill, Status status, List<Source> sources) {}
    record Ref(String id, int version) {}

    private final SkillStore store;
    AgentSkills(SkillStore store) { this.store = store; }

    List<Version> versions() { return store.list(CATEGORY, Version.class); }

    // 归纳把同类型已有内容交给模型更新。版本号在归纳批次的事务内分配。
    List<View> latestDrafts() { return latest(versions().stream().map(Version::skill).toList()); }

    Version draft(MemoryModel.Proposal proposal, List<Source> sources) {
        String type = proposal.taskType();
        var prior = versions().stream().filter(item -> item.skill().id().equals(type))
                .max(Comparator.comparingInt(item -> item.skill().version()));
        int version = prior.map(item -> item.skill().version()).orElse(0) + 1;
        String steps = String.join("\n", java.util.stream.IntStream.range(0, proposal.steps().size())
                .mapToObj(i -> (i + 1) + ". " + proposal.steps().get(i)).toList());
        // JSON 字符串也是合法的 YAML 双引号标量，保留模型文本而不破坏 frontmatter。
        String description = new String(store.bytes(proposal.description()), java.nio.charset.StandardCharsets.UTF_8);
        String content = """
                ---
                name: %s
                description: %s
                ---
                # %s

                ## 适用条件

                %s

                ## 操作步骤

                %s

                ## 回退

                %s
                """.formatted(type, description, proposal.title(), proposal.applicability(), steps, proposal.fallback());
        var view = new View(type, version, type, proposal.title(), proposal.description(), content);
        var lineage = new LinkedHashMap<String, Source>();
        prior.ifPresent(item -> item.sources().forEach(source -> lineage.put(source.traceId(), source)));
        sources.forEach(source -> lineage.put(source.traceId(), source));
        var result = new Version(view, Status.DRAFT, List.copyOf(lineage.values()));
        store.save(CATEGORY, type, version, result, Status.DRAFT.name());
        return result;
    }

    View publish(String id, int version) {
        return store.transaction(() -> {
            Version current = version(id, version);
            if (current.status() != Status.PUBLISHED) {
                store.save(CATEGORY, id, version, new Version(current.skill(), Status.PUBLISHED, current.sources()),
                        Status.PUBLISHED.name());
            }
            return current.skill();
        });
    }

    public View published(String id, int version) {
        var current = version(id, version);
        if (current.status() != Status.PUBLISHED) throw missing();
        return current.skill();
    }

    public List<View> catalog() {
        return latest(versions().stream().filter(item -> item.status() == Status.PUBLISHED).map(Version::skill).toList());
    }

    private static List<View> latest(List<View> values) {
        var result = new LinkedHashMap<String, View>();
        values.stream().sorted(Comparator.comparing(View::id).thenComparing(View::version, Comparator.reverseOrder()))
                .forEach(item -> result.putIfAbsent(item.id(), item));
        return List.copyOf(result.values());
    }

    private Version version(String id, int version) {
        require(validType(id) && version > 0, "无效的 Skill 版本");
        return store.get(CATEGORY, id, version, Version.class).orElseThrow(AgentSkills::missing);
    }

    static boolean validType(String type) { return type != null && type.matches("[a-z0-9]+(?:-[a-z0-9]+)*") && type.length() <= 64; }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Skill 版本不可用");
    }
}
