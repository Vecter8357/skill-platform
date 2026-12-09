package com.melon.skill.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
/**
 * Memory 向量检索配置，描述嵌入服务和 Qdrant 向量库的连接参数。
 */

@ConfigurationProperties("skill-platform.memory.vector-store")
public record MemoryVectorSettings(String provider, Duration recheck, Duration retryDelay, double minScore,
                                   Embedding embedding, Qdrant qdrant) {
    public record Embedding(String url, String model, String apiKey, Duration timeout) {}

    public record Qdrant(String host, int port, boolean useTls, String apiKey, String collectionName,
                         int dimension, String distance, boolean onDisk, boolean autoCreateCollection, Duration timeout) {}
}
