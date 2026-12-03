package com.melon.skill.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties("skill-platform.memory.model")
public record MemoryModelSettings(String apiKey, String modelName, double temperature, String baseUrl, Duration timeout,
                           ImageGeneration imageGeneration) {
    record ImageGeneration(boolean enabled, String modelName, String baseUrl, Duration timeout) {}
}
