package com.melon.skill.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import java.time.Duration;

/** 轨迹批处理与人工发布的运行配置。 */
@ConfigurationProperties("skill-platform.memory")
public record MemorySettings(boolean enabled, String adminToken, int batchSize, Duration settleDelay) {
    public MemorySettings {
        if (enabled && (batchSize < 1 || batchSize > 32 || settleDelay == null || settleDelay.isNegative())) {
            throw new IllegalArgumentException("无效的 Skill 归纳批次配置");
        }
    }
}
