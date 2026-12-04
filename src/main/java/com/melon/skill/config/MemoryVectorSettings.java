package com.melon.skill.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties("skill-platform.memory.vector-store")
public record MemoryVectorSettings(String provider, Duration recheck, Duration retryDelay, double minScore,
                                   Embedding embedding, Qdrant qdrant) {
    public record Embedding(String url, String model, String apiKey, Duration timeout) {}

    public record Qdrant(String host, int port, boolean useTls, String apiKey, String collectionName,
                         int dimension, String distance, boolean onDisk, boolean autoCreateCollection, Duration timeout) {}
}
