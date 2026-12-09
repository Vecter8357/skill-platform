package com.melon.skill.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Map;
/**
 * Skill Memory 总体配置，包含开关、管理员令牌和持久化相关参数。
 */

@ConfigurationProperties("skill-platform.memory")
public record MemorySettings(boolean enabled, String adminToken,
                             Map<String, String> validators, int minSamples, int batchSize, Duration settleDelay,
                             Duration incompleteAfter) {
    public MemorySettings {
        validators = validators == null ? Map.of() : Map.copyOf(validators);
        if (enabled) {
            if (minSamples < 1 || minSamples > 20 || batchSize < 1 || batchSize > 100 ||
                    settleDelay == null || settleDelay.isNegative() || incompleteAfter == null || incompleteAfter.isNegative()) {
                throw new IllegalArgumentException("无效的 Skill Memory 批次配置");
            }
        }
    }
}
