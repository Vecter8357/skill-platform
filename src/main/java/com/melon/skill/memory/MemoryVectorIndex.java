package com.melon.skill.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.melon.skill.config.MemoryVectorSettings;
import com.melon.skill.support.Digests;
import com.melon.skill.workflow.SkillModels;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import io.qdrant.client.grpc.Collections;
import io.qdrant.client.grpc.Common;
import io.qdrant.client.grpc.Points;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static com.melon.skill.support.Checks.require;
import static io.qdrant.client.ConditionFactory.matchKeyword;
import static io.qdrant.client.PointIdFactory.id;
import static io.qdrant.client.QueryFactory.nearest;
import static io.qdrant.client.ValueFactory.value;
import static io.qdrant.client.VectorsFactory.vectors;
import static io.qdrant.client.WithPayloadSelectorFactory.include;

/** Qdrant holds a derived index of published Memory views. H2 owns the canonical records. */
/**
 * Memory 向量索引适配器，负责创建 Qdrant 集合、写入经验向量并执行相似度检索。
 */
@Component
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
@ConditionalOnProperty(prefix = "skill-platform.memory.vector-store", name = "provider", havingValue = "qdrant")
final class MemoryVectorIndex {
    record Hit(String id, int version, float score) {}

    private final MemoryVectorSettings.Qdrant config;
    private final MemoryVectorSettings.Embedding embedding;
    private final Collections.Distance distance;
    private final RestClient embeddings;
    private final QdrantClient client;
    private final String key;
    private final float minScore;
    private final AtomicBoolean created = new AtomicBoolean();
    private volatile boolean ready;

    MemoryVectorIndex(MemoryVectorSettings settings,
                      @Value("${QDRANT_COLLECTION:la4j_agent_sf_bge_m3}") String ragCollection) {
        config = settings.qdrant();
        embedding = settings.embedding();
        require(config.collectionName() != null && !config.collectionName().isBlank()
                && !config.collectionName().equals(ragCollection), "Skill Memory 需要独立的 Qdrant 集合");
        require(config.host() != null && !config.host().isBlank() && config.port() > 0 && config.port() <= 65535
                && config.dimension() > 0 && positive(config.timeout()), "无效的 Skill Memory Qdrant 配置");
        require(positive(settings.recheck()) && positive(settings.retryDelay()) && Float.isFinite((float) settings.minScore()),
                "无效的 Skill Memory 索引处理配置");
        distance = switch (config.distance().toUpperCase(Locale.ROOT)) {
            case "COSINE" -> Collections.Distance.Cosine;
            case "DOT" -> Collections.Distance.Dot;
            case "EUCLID", "EUCLIDEAN" -> Collections.Distance.Euclid;
            case "MANHATTAN" -> Collections.Distance.Manhattan;
            default -> throw new IllegalArgumentException("未知的 Qdrant 距离算法");
        };
        require(distance != Collections.Distance.Cosine || Math.abs(settings.minScore()) <= 1,
                "Skill Memory 余弦分数阈值需要在 -1 到 1 之间");
        minScore = (float) settings.minScore();
        URI endpoint = URI.create(embedding.url());
        require(("http".equals(endpoint.getScheme()) || "https".equals(endpoint.getScheme()))
                && endpoint.getHost() != null && endpoint.getUserInfo() == null
                && embedding.model() != null && !embedding.model().isBlank()
                && positive(embedding.timeout()), "无效的 Skill Memory Embedding 配置");
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(embedding.timeout());
        factory.setReadTimeout(embedding.timeout());
        embeddings = RestClient.builder().requestFactory(factory).build();
        var grpc = QdrantGrpcClient.newBuilder(config.host(), config.port(), config.useTls()).withTimeout(config.timeout());
        if (config.apiKey() != null && !config.apiKey().isBlank()) grpc.withApiKey(config.apiKey());
        client = new QdrantClient(grpc.build());
        var identity = List.of(config.host(), config.port(), config.useTls(), config.collectionName(),
                config.dimension(), distance.name(), embedding.url(), embedding.model(), "published-text-v2");
        key = Digests.sha256(identity.toString().getBytes(StandardCharsets.UTF_8));
    }

    String key() {
        return key;
    }

    boolean consumeCreatedCollection() {
        return created.getAndSet(false);
    }

    Set<Common.PointId> existingPoints(List<Common.PointId> ids) {
        if (ids.isEmpty()) return Set.of();
        ensureCollection();
        var request = Points.GetPoints.newBuilder().setCollectionName(config.collectionName())
                .addAllIds(ids).setWithPayload(include(List.of("indexKey"))).build();
        return await(client.retrieveAsync(request, config.timeout())).stream()
                .filter(point -> value(key).equals(point.getPayloadMap().get("indexKey")))
                .map(Points.RetrievedPoint::getId).collect(Collectors.toSet());
    }

    private synchronized void ensureCollection() {
        if (ready) return;
        if (!await(client.collectionExistsAsync(config.collectionName(), config.timeout()))) {
            if (!config.autoCreateCollection()) throw new Unavailable("Skill Memory Qdrant 集合不存在");
            var params = Collections.VectorParams.newBuilder().setSize(config.dimension()).setDistance(distance)
                    .setOnDisk(config.onDisk()).build();
            await(client.createCollectionAsync(config.collectionName(), params, config.timeout()));
            created.set(true);
        }
        var info = await(client.getCollectionInfoAsync(config.collectionName(), config.timeout()));
        var params = info.getConfig().getParams().getVectorsConfig().getParams();
        if (params.getSize() != config.dimension() || params.getDistance() != distance) {
            throw new Unavailable("Skill Memory Qdrant 集合的向量维度或距离算法不匹配");
        }
        ready = true;
    }

    void upsert(MemoryPublished.View view) {
        ensureCollection();
        var point = Points.PointStruct.newBuilder().setId(pointId(view.id(), view.version()))
                .setVectors(vectors(embed(indexText(view))))
                .putPayload("memoryId", value(view.id()))
                .putPayload("version", value(view.version()))
                .putPayload("intent", value(view.intent()))
                .putPayload("scope", value(scope(view.skill())))
                .putPayload("indexKey", value(key())).build();
        await(client.upsertAsync(Points.UpsertPoints.newBuilder().setCollectionName(config.collectionName())
                .setWait(true).addPoints(point).build(), config.timeout()));
    }

    void delete(String memoryId, int version) {
        ensureCollection();
        var ids = Points.PointsIdsList.newBuilder().addIds(pointId(memoryId, version));
        await(client.deleteAsync(Points.DeletePoints.newBuilder().setCollectionName(config.collectionName()).setWait(true)
                .setPoints(Points.PointsSelector.newBuilder().setPoints(ids)).build(), config.timeout()));
    }

    List<Hit> search(String query, String intent, SkillModels.Ref skill, int limit) {
        ensureCollection();
        var filter = Common.Filter.newBuilder().addMust(matchKeyword("indexKey", key))
                .addMust(matchKeyword("scope", scope(skill)));
        if (intent != null) filter.addMust(matchKeyword("intent", intent));
        var request = Points.QueryPoints.newBuilder().setCollectionName(config.collectionName())
                .setQuery(nearest(embed(query))).setFilter(filter).setScoreThreshold(minScore)
                .setLimit(limit).setWithPayload(include(List.of("memoryId", "version"))).build();
        List<Hit> hits = new ArrayList<>();
        for (var point : await(client.queryAsync(request, config.timeout()))) {
            var payload = point.getPayloadMap();
            var memory = payload.get("memoryId");
            var version = payload.get("version");
            if (memory != null && version != null && version.getIntegerValue() > 0
                    && version.getIntegerValue() <= Integer.MAX_VALUE && Float.isFinite(point.getScore())) {
                hits.add(new Hit(memory.getStringValue(), (int) version.getIntegerValue(), point.getScore()));
            }
        }
        return List.copyOf(hits);
    }

    private List<Float> embed(String text) {
        JsonNode reply;
        try {
            reply = embeddings.post().uri(embedding.url()).headers(headers -> {
                if (embedding.apiKey() != null && !embedding.apiKey().isBlank()) headers.setBearerAuth(embedding.apiKey());
            }).body(Map.of("model", embedding.model(), "input", text)).retrieve().body(JsonNode.class);
        } catch (RestClientException error) {
            throw new Unavailable("Skill Memory Embedding 请求失败");
        }
        JsonNode raw = reply == null ? null : reply.path("data").path(0).path("embedding");
        if (raw == null || !raw.isArray() || raw.size() != config.dimension()) {
            throw new Unavailable("Skill Memory Embedding 输出维度不匹配");
        }
        List<Float> vector = new ArrayList<>(raw.size());
        boolean nonzero = false;
        for (JsonNode value : raw) {
            float number = value.floatValue();
            if (!value.isNumber() || !Float.isFinite(number)) throw new Unavailable("Skill Memory Embedding 包含无效数值");
            vector.add(number);
            nonzero |= number != 0;
        }
        if (!nonzero) throw new Unavailable("Skill Memory Embedding 返回零向量");
        return vector;
    }

    private static String indexText(MemoryPublished.View view) {
        StringBuilder text = new StringBuilder(view.summary());
        view.rules().forEach(rule -> text.append('\n').append(rule.condition()).append('\n').append(rule.action()));
        return text.toString();
    }

    private static String scope(SkillModels.Ref skill) {
        return skill == null ? "task" : "skill:" + skill.id() + ":" + skill.version();
    }

    static Common.PointId pointId(String memoryId, int version) {
        return id(UUID.nameUUIDFromBytes((memoryId + ":" + version).getBytes(StandardCharsets.UTF_8)));
    }

    private <T> T await(Future<T> request) {
        try {
            return request.get(config.timeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException stopped) {
            request.cancel(true);
            Thread.currentThread().interrupt();
            throw new Unavailable("Skill Memory Qdrant 请求中断");
        } catch (ExecutionException | TimeoutException unavailable) {
            request.cancel(true);
            ready = false;
            throw new Unavailable("Skill Memory Qdrant 请求失败");
        }
    }

    private static boolean positive(Duration duration) {
        return duration != null && !duration.isNegative() && !duration.isZero();
    }

    @PreDestroy
    void close() {
        client.close();
    }

    static final class Unavailable extends RuntimeException {
        Unavailable(String message) { super(message); }
    }
}
