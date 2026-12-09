package com.melon.skill.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
/**
 * Memory 模型调用配置，包括模型名称、接口地址、超时和图像生成配置。
 */

@ConfigurationProperties("skill-platform.memory.model")
public record MemoryModelSettings(String apiKey, String modelName, double temperature, String baseUrl, Duration timeout,
                           ImageGeneration imageGeneration) {
    record ImageGeneration(boolean enabled, String modelName, String baseUrl, Duration timeout) {}
}
