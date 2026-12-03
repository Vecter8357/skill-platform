package com.melon.skill.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.melon.skill.config.SkillSettings;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static com.melon.skill.support.Checks.require;
import static com.melon.skill.workflow.SkillGraph.*;
import static com.melon.skill.workflow.SkillModels.*;

@Service
final class SkillMatcher {
    private final SkillRegistry registry;
    private final SkillSettings settings;
    private final RestClient embeddings;
    private final Map<String, double[]> cache = new ConcurrentHashMap<>();

    SkillMatcher(SkillRegistry registry, SkillSettings settings) {
        this.registry = registry;
        this.settings = settings;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2));
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.embeddings = RestClient.builder().requestFactory(factory).build();
    }

    List<Match> match(String intent, JsonNode input) {
        slug(intent);
        require(input != null && input.isObject(), "匹配输入需要 JSON 对象");
        List<Match> matches = new ArrayList<>();
        Map<String, Version> latest = new HashMap<>();
        for (Version version : registry.versions()) {
            if (version.status() == Status.ACTIVE) latest.merge(version.definition().id(), version,
                    (a, b) -> a.definition().version() >= b.definition().version() ? a : b);
        }
        for (Version version : latest.values()) {
            Definition definition = version.definition();
            try {
                validate(input, definition.inputSchema());
            } catch (IllegalArgumentException invalid) {
                continue;
            }
            double structure = (double) input.size() / Math.max(1, definition.inputSchema().path("properties").size());
            if (definition.inputSchema().path("properties").isEmpty()) structure = 1;
            Similarity similarity = similarity(intent, definition.intent());
            double score = 0.6 * structure + 0.4 * similarity.score();
            if (score < 0.88) continue;
            SkillView view = registry.view(version);
            if (!view.executable()) continue;
            String decision = "SUGGEST";
            if (score >= 0.94 && similarity.verified() && version.autoEnabled()
                    && view.readOnly()) {
                decision = "AUTO";
            } else if (!view.readOnly()) {
                decision = "CONFIRM";
            }
            matches.add(new Match(definition.id(), definition.version(), score, decision, definition.intent()));
        }
        matches.sort(Comparator.comparingDouble(Match::score).reversed().thenComparing(Match::id));
        for (int index = 0; index < matches.size(); index++) {
            Match item = matches.get(index);
            boolean unique = index == 0 && (matches.size() == 1 || item.score() - matches.get(1).score() >= 0.02);
            if ("AUTO".equals(item.decision()) && !unique) {
                matches.set(index, new Match(item.id(), item.version(), item.score(), "SUGGEST", item.intent()));
            }
        }
        return matches;
    }

    private Similarity similarity(String left, String right) {
        if (left.equals(right)) return new Similarity(1, true);
        double[] a = embedding(left);
        double[] b = embedding(right);
        if (a != null && b != null && a.length == b.length) {
            return new Similarity(cosine(a, b), true);
        }
        Map<String, Integer> aGrams = grams(left);
        Map<String, Integer> bGrams = grams(right);
        double dot = aGrams.entrySet().stream().mapToDouble(entry -> entry.getValue() * bGrams.getOrDefault(entry.getKey(), 0)).sum();
        double aNorm = aGrams.values().stream().mapToDouble(count -> count * count).sum();
        double bNorm = bGrams.values().stream().mapToDouble(count -> count * count).sum();
        return new Similarity(dot / Math.sqrt(aNorm * bNorm), false);
    }

    private double[] embedding(String intent) {
        if (settings.embeddingUrl() == null || settings.embeddingUrl().isBlank()
                || settings.embeddingModel() == null || settings.embeddingModel().isBlank()) return null;
        double[] existing = cache.get(intent);
        if (existing != null) return existing;
        try {
            JsonNode reply = embeddings.post().uri(settings.embeddingUrl())
                    .headers(headers -> {
                        if (settings.embeddingKey() != null && !settings.embeddingKey().isBlank()) {
                            headers.setBearerAuth(settings.embeddingKey());
                        }
                    })
                    .body(Map.of("model", settings.embeddingModel(), "input", intent))
                    .retrieve().body(JsonNode.class);
            JsonNode vector = reply == null ? null : reply.path("data").path(0).path("embedding");
            if (vector == null || !vector.isArray() || vector.isEmpty() || vector.size() > 4096) return null;
            double[] result = new double[vector.size()];
            for (int index = 0; index < result.length; index++) {
                if (!vector.get(index).isNumber() || !Double.isFinite(vector.get(index).asDouble())) return null;
                result[index] = vector.get(index).asDouble();
            }
            if (cosine(result, result) == 0) return null;
            if (cache.size() >= 256) cache.clear();
            cache.put(intent, result);
            return result;
        } catch (RestClientException unavailable) {
            return null;
        }
    }

    private static Map<String, Integer> grams(String value) {
        String padded = "^" + value + "$";
        Map<String, Integer> counts = new HashMap<>();
        for (int index = 0; index + 2 <= padded.length(); index++) {
            counts.merge(padded.substring(index, index + 2), 1, Integer::sum);
        }
        return counts;
    }

    private static double cosine(double[] a, double[] b) {
        double dot = 0;
        double left = 0;
        double right = 0;
        for (int index = 0; index < a.length; index++) {
            dot += a[index] * b[index];
            left += a[index] * a[index];
            right += b[index] * b[index];
        }
        double score = dot / Math.sqrt(left * right);
        return Double.isFinite(score) ? Math.clamp(score, 0, 1) : 0;
    }

    private record Similarity(double score, boolean verified) {}
}
