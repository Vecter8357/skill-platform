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
import java.util.Set;

import static com.melon.skill.memory.MemoryRecords.*;
import static com.melon.skill.support.Checks.require;
import static com.melon.skill.support.Checks.traceIdentifier;

@Service
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
final class MemoryPublished {
    record PublicRule(String condition, String action) {}
    record View(String id, int version, String intent, SkillModels.Ref skill, String summary,
                List<PublicRule> rules, String validation, String fallback, int evidenceCount) {}
    record Review(boolean replayPassed, String evaluationRef) {}
    record Search(String intent, SkillModels.Ref skill, Set<CapabilityRef> allowedCapabilities) {}
    private record Release(View view, String candidateId, String evaluationRef, Set<CapabilityRef> capabilities) {}

    private final JdbcTemplate jdbc;
    private final SkillStore store;
    private final MemoryWorkStore work;
    private final SkillRegistry registry;
    private final SkillCapabilities capabilities;
    private final MemoryReplay replay;

    MemoryPublished(JdbcTemplate jdbc, SkillStore store, MemoryWorkStore work, SkillRegistry registry,
                    SkillCapabilities capabilities, MemoryReplay replay) {
        this.jdbc = jdbc;
        this.store = store;
        this.work = work;
        this.registry = registry;
        this.capabilities = capabilities;
        this.replay = replay;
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
        Candidate candidate = work.get(candidateId);
        if (candidate == null) throw missing();
        require(compatible(candidate), "经验依赖的能力契约已变化");
        return store.transaction(() -> {
            require(candidate.evidence().stream().allMatch(work::current), "经验来源已变化，需要重新评估");
            List<Release> previous = jdbc.query("SELECT payload FROM memory_published WHERE candidate_id=?",
                    (rs, index) -> decode(rs.getString(1)), candidateId);
            if (!previous.isEmpty() && review.evaluationRef().equals(previous.getFirst().evaluationRef())) {
                return previous.getFirst().view();
            }
            MemoryReplay.Report evaluation = replay.report(review.evaluationRef());
            require(evaluation != null && evaluation.passed() && candidateId.equals(evaluation.candidateId()),
                    "没有与候选版本关联的通过记录");
            require(replay.current(evaluation), "回放证据已变更，需要重新评估");
            if (!previous.isEmpty()) return previous.getFirst().view();
            String id = "mem-" + candidate.group();
            Integer version = jdbc.queryForObject("SELECT COALESCE(MAX(version),0)+1 FROM memory_published WHERE memory_id=?",
                    Integer.class, id);
            Draft draft = candidate.draft();
            View view = new View(id, version, candidate.intent(), candidate.skill(), draft.summary(),
                    draft.rules().stream().map(rule -> new PublicRule(rule.condition(), rule.action())).toList(),
                    draft.validation(), draft.fallback(), candidate.evidence().size());
            jdbc.update("UPDATE memory_published SET active=FALSE WHERE memory_id=?", id);
            jdbc.update("INSERT INTO memory_published (memory_id,version,intent,candidate_id,active,payload) VALUES(?,?,?,?,TRUE,?)",
                    id, version, candidate.intent(), candidate.id(),
                    new String(store.bytes(new Release(view, candidate.id(), review.evaluationRef(), candidate.capabilities())),
                            StandardCharsets.UTF_8));
            return view;
        });
    }

    MemoryReplay.Report evaluate(String candidateId, List<MemoryReplay.Case> cases) {
        Candidate candidate = work.get(candidateId);
        if (candidate == null) throw missing();
        return replay.evaluate(candidate, cases);
    }

    void disable(String id, int version) {
        traceIdentifier(id);
        if (jdbc.update("UPDATE memory_published SET active=FALSE WHERE memory_id=? AND version=?", id, version) != 1) throw missing();
    }

    View activate(String id, int version) {
        traceIdentifier(id);
        Release release = released(id, version, false);
        Candidate candidate = work.get(release.candidateId());
        require(candidate != null && compatible(candidate), "经验依赖的能力契约已变化");
        return store.transaction(() -> {
            require(candidate.evidence().stream().allMatch(work::current), "经验来源已变化，需要重新评估");
            jdbc.update("UPDATE memory_published SET active=FALSE WHERE memory_id=?", id);
            jdbc.update("UPDATE memory_published SET active=TRUE WHERE memory_id=? AND version=?", id, version);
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

    void requireRelease(String id, int version) {
        released(id, version, false);
    }

    List<View> search(Search request) {
        require(request != null, "缺少经验检索参数");
        traceIdentifier(request.intent());
        Set<CapabilityRef> allowed = request.allowedCapabilities() == null ? Set.of() : request.allowedCapabilities();
        require(allowed.size() <= 128, "可用能力列表过大");
        for (CapabilityRef ref : allowed) {
            require(ref != null && ref.version() > 0, "缺少能力版本");
            traceIdentifier(ref.id());
        }
        return jdbc.query("SELECT payload FROM memory_published WHERE intent=? AND active=TRUE ORDER BY version DESC,memory_id LIMIT 40",
                        (rs, index) -> decode(rs.getString(1)), request.intent()).stream()
                .filter(item -> java.util.Objects.equals(item.view().skill(), request.skill()))
                .filter(item -> allowed.containsAll(item.capabilities()))
                .filter(this::available)
                .limit(3).map(Release::view).toList();
    }

    private boolean available(Release release) {
        Candidate candidate = work.get(release.candidateId());
        return candidate != null && candidate.evidence().stream().allMatch(work::current) && compatible(candidate);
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
        return jdbc.query("SELECT payload FROM memory_published WHERE memory_id=? AND version=? AND (?=FALSE OR active=TRUE)",
                (rs, index) -> decode(rs.getString(1)), id, version, activeOnly).stream().findFirst().orElseThrow(MemoryPublished::missing);
    }

    private Release decode(String payload) {
        return store.read(payload.getBytes(StandardCharsets.UTF_8), Release.class);
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到经验版本");
    }
}
