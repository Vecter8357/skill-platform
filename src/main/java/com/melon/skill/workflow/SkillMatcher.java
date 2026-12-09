package com.melon.skill.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.melon.skill.config.SkillSettings;
import com.melon.skill.storage.SkillStore;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.melon.skill.support.Checks.require;
import static com.melon.skill.workflow.SkillGraph.*;
import static com.melon.skill.workflow.SkillModels.*;
/**
 * Skill 匹配服务，结合结构匹配和语义相似度为请求选择候选技能。
 */

@Service
public final class SkillMatcher {
    private final SkillRegistry registry;
    private final SkillSettings settings;
    private final SharedEmbeddingClient embeddingClient;
    private final SkillStore store;

    SkillMatcher(SkillRegistry registry, SkillSettings settings,
                 SharedEmbeddingClient embeddingClient, SkillStore store) {
        this.registry = registry;
        this.settings = settings;
        this.embeddingClient = embeddingClient;
        this.store = store;
    }

    public List<Match> match(String intent, JsonNode input) {
        slug(intent);
        require(input != null && input.isObject(), "匹配输入需要 JSON 对象");
        SkillSettings.MatchingSettings cfg = settings.matching();
        Collection<Version> active = registry.activeLatestVersions();

        List<Match> matches = new ArrayList<>();
        // 快路径：精确意图匹配且结构完全吻合，无需触发远程向量计算
        for (Version version : active) {
            Definition definition = version.definition();
            if (!intent.equals(definition.intent())) continue;
            Match evaluated = evaluate(version, intent, input, cfg, true);
            if (evaluated != null) matches.add(evaluated);
        }
        if (matches.size() == 1 && "AUTO".equals(matches.getFirst().decision()) && matches.getFirst().score() >= 0.999) {
            return matches;
        }

        matches.clear();
        for (Version version : active) {
            Match evaluated = evaluate(version, intent, input, cfg, false);
            if (evaluated != null) matches.add(evaluated);
        }
        matches.sort(Comparator.comparingDouble(Match::score).reversed().thenComparing(Match::id));
        if (matches.size() > cfg.topK()) {
            matches = new ArrayList<>(matches.subList(0, cfg.topK()));
        }
        for (int index = 0; index < matches.size(); index++) {
            Match item = matches.get(index);
            boolean unique = index == 0 && (matches.size() == 1 || item.score() - matches.get(1).score() >= cfg.autoMargin());
            if ("AUTO".equals(item.decision()) && !unique) {
                matches.set(index, new Match(item.id(), item.version(), item.score(), "SUGGEST", item.intent()));
            }
        }
        return matches;
    }

    private Match evaluate(Version version, String intent, JsonNode input,
                           SkillSettings.MatchingSettings cfg, boolean exactOnly) {
        Definition definition = version.definition();
        try {
            validate(input, definition.inputSchema());
        } catch (IllegalArgumentException invalid) {
            return null;
        }
        double structure = (double) input.size() / Math.max(1, definition.inputSchema().path("properties").size());
        if (definition.inputSchema().path("properties").isEmpty()) structure = 1;
        Similarity similarity = exactOnly ? new Similarity(1, true) : similarity(intent, definition.intent());
        double score = cfg.structureWeight() * structure + cfg.similarityWeight() * similarity.score();
        if (score < cfg.minScore()) return null;
        SkillView view = registry.view(version);
        if (!view.executable()) return null;
        String decision = "SUGGEST";
        if (score >= cfg.autoScore() && similarity.verified() && version.autoEnabled() && view.readOnly()) {
            decision = "AUTO";
        } else if (!view.readOnly()) {
            decision = "CONFIRM";
        }
        return new Match(definition.id(), definition.version(), score, decision, definition.intent());
    }

    private Similarity similarity(String left, String right) {
        if (left.equals(right)) return new Similarity(1, true);
        double[] a = resolveEmbedding(left);
        double[] b = resolveEmbedding(right);
        if (a != null && b != null && a.length == b.length) {
            return new Similarity(SharedEmbeddingClient.cosine(a, b), true);
        }
        Map<String, Integer> aGrams = grams(left);
        Map<String, Integer> bGrams = grams(right);
        double dot = aGrams.entrySet().stream().mapToDouble(entry -> entry.getValue() * bGrams.getOrDefault(entry.getKey(), 0)).sum();
        double aNorm = aGrams.values().stream().mapToDouble(count -> count * count).sum();
        double bNorm = bGrams.values().stream().mapToDouble(count -> count * count).sum();
        return new Similarity(dot / Math.sqrt(aNorm * bNorm), false);
    }

    private double[] resolveEmbedding(String intent) {
        if (!embeddingClient.configured()) return null;
        double[] cached = embeddingClient.getCached(intent);
        if (cached != null) return cached;
        String persistKey = settings.embeddingModel() + ":" + intent;
        var persisted = store.get("skill-embedding", persistKey, 0, double[].class);
        if (persisted.isPresent()) {
            embeddingClient.putIfAbsent(intent, persisted.get());
            return persisted.get();
        }
        double[] fetched = embeddingClient.embed(intent);
        if (fetched != null) {
            store.save("skill-embedding", persistKey, 0, fetched);
        }
        return fetched;
    }

    private static Map<String, Integer> grams(String value) {
        String padded = "^" + value + "$";
        Map<String, Integer> counts = new HashMap<>();
        for (int index = 0; index + 2 <= padded.length(); index++) {
            counts.merge(padded.substring(index, index + 2), 1, Integer::sum);
        }
        return counts;
    }

    private record Similarity(double score, boolean verified) {}
}
