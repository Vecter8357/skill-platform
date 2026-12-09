package com.melon.skill.memory;

import com.melon.skill.workflow.SkillModels;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.melon.skill.memory.MemoryRecords.CapabilityRef;
import static com.melon.skill.memory.MemoryTaskContext.Code;
import static com.melon.skill.support.Checks.require;
import static com.melon.skill.support.Checks.traceIdentifier;
/**
 * Memory 相似检索服务，组合向量检索与文本匹配返回相关已发布经验。
 */

@Service
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
public final class MemorySimilaritySearch {
    public record Request(String query, String intent, SkillModels.Ref skill, Set<CapabilityRef> allowedCapabilities, Integer limit,
                   Set<Code> requiredConstraints, String taskContextId) {}
    public record Match(MemoryPublished.View memory, Float score, String matchType) {}

    private final MemoryVectorIndex index;
    private final MemoryPublished published;

    MemorySimilaritySearch(ObjectProvider<MemoryVectorIndex> index, MemoryPublished published) {
        this.index = index.getIfAvailable();
        this.published = published;
    }

    public List<Match> search(Request request, String auth) {
        require(request != null && request.query() != null && !request.query().isBlank()
                && request.query().length() <= 800, "任务描述必须包含 1 至 800 个字符");
        if (request.intent() != null) traceIdentifier(request.intent());
        if (request.skill() != null) {
            traceIdentifier(request.skill().id());
            require(request.skill().version() > 0, "缺少 Skill 版本");
        }
        Set<CapabilityRef> allowed = MemoryPublished.validCapabilities(request.allowedCapabilities());
        Set<Code> required = published.queryRequirements(request.requiredConstraints(), request.taskContextId(), request.intent(), auth);
        int limit = request.limit() == null ? 3 : request.limit();
        require(limit >= 1 && limit <= 10, "相似经验检索数量须在 1 至 10 之间");
        try {
            if (index == null) throw new MemoryVectorIndex.Unavailable("Skill Memory 向量检索未启用");
            // Over-fetch in Qdrant. Only H2 can decide whether a release remains valid at query time.
            var hits = index.search(request.query().strip(), request.intent(), request.skill(), Math.max(20, limit * 5));
            Set<String> seen = new HashSet<>();
            return hits.stream().filter(hit -> seen.add(hit.id() + ":" + hit.version()))
                    .flatMap(hit -> published.searchHit(hit, request.intent(), request.skill(), allowed, required)
                            .map(memory -> new Match(memory, hit.score(), "SEMANTIC")).stream())
                    .limit(limit).toList();
        } catch (MemoryVectorIndex.Unavailable unavailable) {
            if (request.intent() == null) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, unavailable.getMessage());
            }
            var exact = published.search(new MemoryPublished.Search(request.intent(), request.skill(), allowed, required, null), auth);
            return exact.stream().limit(limit).map(memory -> new Match(memory, null, "EXACT")).toList();
        }
    }
}
