package com.melon.skill.memory;

import com.melon.skill.storage.SkillStore;
import com.melon.skill.workflow.SkillCapabilities;
import com.melon.skill.workflow.SkillModels;
import com.melon.skill.workflow.SkillRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static com.melon.skill.memory.MemoryRecords.*;
import static com.melon.skill.memory.MemoryTaskContext.Code;
import static com.melon.skill.support.Checks.require;
import static com.melon.skill.support.Checks.traceIdentifier;
/**
 * 已发布经验查询服务，按技能、能力和约束过滤可对外使用的经验。
 */

@Service
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
public final class MemoryPublished {
    public record PublicRule(String condition, String action) {}
    public record View(String id, int version, String intent, SkillModels.Ref skill, String summary,
                List<PublicRule> rules, String validation, String fallback, int evidenceCount, List<Code> verifiedConstraints,
                String memoryText, String memoryDigest) {
        public View {
            verifiedConstraints = verifiedConstraints == null ? List.of() : List.copyOf(verifiedConstraints);
        }
    }
    record Review(boolean replayPassed, String evaluationRef) {}
    public record Search(String intent, SkillModels.Ref skill, Set<CapabilityRef> allowedCapabilities,
                         Set<Code> requiredConstraints, String taskContextId) {}
    private record Release(View view, String candidateId, String evaluationRef, Set<CapabilityRef> capabilities) {}

    private final JdbcTemplate jdbc;
    private final SkillStore store;
    private final MemoryWorkStore work;
    private final SkillRegistry registry;
    private final SkillCapabilities capabilities;
    private final MemoryReplay replay;
    private final MemoryVectorQueue vectorQueue;
    private final MemoryTaskInbox tasks;

    MemoryPublished(JdbcTemplate jdbc, SkillStore store, MemoryWorkStore work, SkillRegistry registry,
                    SkillCapabilities capabilities, MemoryReplay replay, MemoryVectorQueue vectorQueue, MemoryTaskInbox tasks) {
        this.jdbc = jdbc;
        this.store = store;
        this.work = work;
        this.registry = registry;
        this.capabilities = capabilities;
        this.replay = replay;
        this.vectorQueue = vectorQueue;
        this.tasks = tasks;
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS memory_published (
                    memory_id VARCHAR(68) NOT NULL, version INTEGER NOT NULL, intent VARCHAR(120) NOT NULL,
                    candidate_id VARCHAR(68) NOT NULL UNIQUE, active BOOLEAN NOT NULL, payload CLOB NOT NULL,
                    PRIMARY KEY(memory_id,version)
                )
                """);
        jdbc.execute("CREATE INDEX IF NOT EXISTS memory_published_intent_idx ON memory_published(intent,active)");
    }

    View publish(String candidateId, Review review) {
        traceIdentifier(candidateId);
        require(review != null && review.replayPassed(), "发布需要回放通过的审核记录");
        traceIdentifier(review.evaluationRef());
        return store.transaction(() -> {
            Candidate candidate = work.get(candidateId);
            if (candidate == null) throw missing();
            require(compatible(candidate), "经验依赖的能力契约已变化");
            require(candidate.evidence().stream().allMatch(work::current), "经验来源已变化，需要重新评估");
            List<Release> previous = jdbc.query("SELECT payload FROM memory_published WHERE candidate_id=?",
                    (rs, index) -> decode(rs.getString(1)), candidateId);
            if (!previous.isEmpty() && review.evaluationRef().equals(previous.getFirst().evaluationRef())) {
                require(reviewCurrent(previous.getFirst()), "经验回放证据已变更，需要重新评估");
                return previous.getFirst().view();
            }
            MemoryReplay.Report evaluation = replay.report(review.evaluationRef());
            require(evaluation != null && evaluation.passed() && candidateId.equals(evaluation.candidateId()),
                    "没有与候选版本关联的通过记录");
            require(replay.current(evaluation), "回放证据已变更，需要重新评估");
            if (!previous.isEmpty()) {
                require(reviewCurrent(previous.getFirst()), "已发布版本的回放证据失效，需要重新生成候选");
                return previous.getFirst().view();
            }
            String id = "mem-" + candidate.group();
            Integer version = jdbc.queryForObject("SELECT COALESCE(MAX(version),0)+1 FROM memory_published WHERE memory_id=?",
                    Integer.class, id);
            Draft draft = candidate.draft();
            View view = new View(id, version, candidate.intent(), candidate.skill(), draft.summary(),
                    draft.rules().stream().map(rule -> new PublicRule(rule.condition(), rule.action())).toList(),
                    draft.validation(), draft.fallback(), candidate.evidence().size(),
                    candidate.requiredConstraints().stream().sorted().toList(),
                    candidate.revision() == null ? null : candidate.revision().memoryText(),
                    candidate.revision() == null ? null : candidate.revision().memoryDigest());
            jdbc.update("UPDATE memory_published SET active=FALSE WHERE memory_id=?", id);
            jdbc.update("INSERT INTO memory_published (memory_id,version,intent,candidate_id,active,payload) VALUES(?,?,?,?,TRUE,?)",
                    id, version, candidate.intent(), candidate.id(),
                    new String(store.bytes(new Release(view, candidate.id(), review.evaluationRef(), candidate.capabilities())),
                            StandardCharsets.UTF_8));
            vectorQueue.changed(id);
            return view;
        });
    }

    MemoryReplay.Report evaluate(String candidateId, List<MemoryReplay.Case> cases) {
        return store.transaction(() -> {
            Candidate candidate = work.get(candidateId);
            if (candidate == null) throw missing();
            return replay.evaluate(candidate, cases);
        });
    }

    void disable(String id, int version) {
        traceIdentifier(id);
        store.transaction(() -> {
            if (jdbc.update("UPDATE memory_published SET active=FALSE WHERE memory_id=? AND version=?", id, version) != 1) throw missing();
            vectorQueue.changed(id);
            return null;
        });
    }

    View activate(String id, int version) {
        traceIdentifier(id);
        return store.transaction(() -> {
            Release release = released(id, version, false);
            Candidate candidate = work.get(release.candidateId());
            require(candidate != null && compatible(candidate), "经验依赖的能力契约已变化");
            require(candidate.evidence().stream().allMatch(work::current), "经验来源已变化，需要重新评估");
            require(reviewCurrent(release), "经验回放证据已变更，需要重新评估");
            jdbc.update("UPDATE memory_published SET active=FALSE WHERE memory_id=?", id);
            jdbc.update("UPDATE memory_published SET active=TRUE WHERE memory_id=? AND version=?", id, version);
            vectorQueue.changed(id);
            return release.view();
        });
    }

    View get(String id, int version) {
        traceIdentifier(id);
        Release release = released(id, version, true);
        if (!available(release)) throw missing();
        return release.view();
    }

    boolean hasEvidence(String id, int version, String traceId) {
        Release release = released(id, version, false);
        Candidate candidate = work.get(release.candidateId());
        return candidate != null && candidate.evidence().stream().anyMatch(sample -> sample.traceId().equals(traceId));
    }

    Optional<View> indexable(String id, int version) {
        return findRelease(id, version, true).filter(this::available).map(Release::view);
    }

    void requireRelease(String id, int version) {
        released(id, version, false);
    }

    public List<View> search(Search request, String auth) {
        require(request != null, "缺少经验检索参数");
        traceIdentifier(request.intent());
        Set<CapabilityRef> allowed = validCapabilities(request.allowedCapabilities());
        Set<Code> required = queryRequirements(request.requiredConstraints(), request.taskContextId(), request.intent(), auth);
        return jdbc.query("SELECT payload FROM memory_published WHERE intent=? AND active=TRUE ORDER BY version DESC,memory_id LIMIT 40",
                        (rs, index) -> decode(rs.getString(1)), request.intent()).stream()
                .filter(item -> visible(item, request.skill(), allowed, required))
                .limit(3).map(Release::view).toList();
    }

    static Set<CapabilityRef> validCapabilities(Set<CapabilityRef> capabilities) {
        Set<CapabilityRef> allowed = capabilities == null ? Set.of() : capabilities;
        require(allowed.size() <= 128, "可用能力列表过大");
        for (CapabilityRef ref : allowed) {
            require(ref != null && ref.version() > 0, "缺少能力版本");
            traceIdentifier(ref.id());
        }
        return allowed;
    }

    static Set<Code> validRequirements(Set<Code> required) {
        if (required == null) return Set.of();
        require(required.stream().noneMatch(java.util.Objects::isNull) && !MemoryTaskEvidence.conflict(required, required),
                "任务检索约束无效或相互冲突");
        return required;
    }

    Set<Code> queryRequirements(Set<Code> provided, String taskContextId, String intent, String auth) {
        if (taskContextId == null) return validRequirements(provided);
        // A bound context owns the hard requirements for this retrieval.
        Set<Code> required = tasks.requiredForSearch(taskContextId, intent, auth);
        require(provided == null || required.equals(provided), "检索约束与任务上下文不一致");
        return required;
    }

    Optional<View> searchHit(MemoryVectorIndex.Hit hit, String intent, SkillModels.Ref skill, Set<CapabilityRef> allowed,
                             Set<Code> required) {
        return findRelease(hit.id(), hit.version(), true)
                .filter(item -> intent == null || intent.equals(item.view().intent()))
                .filter(item -> visible(item, skill, allowed, required)).map(Release::view);
    }

    private boolean visible(Release item, SkillModels.Ref skill, Set<CapabilityRef> allowed, Set<Code> required) {
        return java.util.Objects.equals(item.view().skill(), skill)
                && allowed.containsAll(item.capabilities())
                && item.view().verifiedConstraints().containsAll(required)
                && (item.view().memoryDigest() == null || required.containsAll(item.view().verifiedConstraints()))
                && available(item);
    }

    private boolean available(Release release) {
        Candidate candidate = work.get(release.candidateId());
        return candidate != null && candidate.evidence().stream().allMatch(work::current) && reviewCurrent(release)
                && compatible(candidate);
    }

    private boolean reviewCurrent(Release release) {
        if (release.view().verifiedConstraints().isEmpty()) return true;
        var report = replay.report(release.evaluationRef());
        return report != null && replay.current(report);
    }

    private boolean compatible(Candidate candidate) {
        try {
            if (candidate.skill() != null) return registry.view(registry.get(candidate.skill())).executable();
            return !candidate.capabilities().isEmpty() && candidate.capabilities().stream().allMatch(ref -> {
                var current = capabilities.find(ref.id());
                return current.enabled() && current.version() == ref.version() && current.effect() == SkillModels.Effect.READ_ONLY;
            });
        } catch (IllegalArgumentException unavailable) {
            return false;
        }
    }

    private Release released(String id, int version, boolean activeOnly) {
        return findRelease(id, version, activeOnly).orElseThrow(MemoryPublished::missing);
    }

    private Optional<Release> findRelease(String id, int version, boolean activeOnly) {
        return jdbc.query("SELECT payload FROM memory_published WHERE memory_id=? AND version=? AND (?=FALSE OR active=TRUE)",
                (rs, index) -> decode(rs.getString(1)), id, version, activeOnly).stream().findFirst();
    }

    private Release decode(String payload) {
        return store.read(payload.getBytes(StandardCharsets.UTF_8), Release.class);
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到经验版本");
    }
}
